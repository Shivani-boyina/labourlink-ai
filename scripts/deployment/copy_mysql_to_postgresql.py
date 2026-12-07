"""Copy an approved MySQL snapshot into a fresh, pre-migrated PostgreSQL schema."""

import argparse
from datetime import date, datetime
from hashlib import sha256
import json
import os
import re
import sys

import mysql.connector
import psycopg
from psycopg import sql


# Parent tables precede their dependents. Archive IDs are preserved as stored.
TABLES = {
    'workers': ('worker_id',), 'contractors': ('contractor_id',), 'jobs': ('job_id',),
    'applications': ('application_id',), 'labours': ('id',),
    'archived_application_history': ('application_id',),
    'archived_application_worker_access': ('application_id', 'worker_id'),
    'worker_allocations': ('allocation_id',), 'daily_attendance': ('attendance_id',),
    'replacement_requests': ('id',), 'replacement_offers': ('id',), 'replacement_coverage': ('id',),
    'attendance_corrections': ('id',), 'worker_reviews': ('id',), 'analytics_validation_runs': ('id',),
}
ARCHIVE_TABLES = {'archived_application_history', 'archived_application_worker_access'}
ENGAGEMENT_COLUMNS = ('job_id', 'worker_id', 'contractor_id', 'evidence_date', 'attendance_id', 'coverage_id')


class VerificationError(Exception):
    """Safe user-facing failure. Messages must contain no private values."""


def batches(cursor):
    while rows := cursor.fetchmany(500):
        yield rows


def digest_rows(digest, rows):
    for row in rows:
        digest.update(json.dumps(row, ensure_ascii=False, allow_nan=False,
                                 separators=(',', ':'), default=encode_time).encode('utf-8'))
        digest.update(b'\n')


def encode_time(value):
    if isinstance(value, (datetime, date)):
        return value.isoformat()
    raise VerificationError('Unexpected value type in the source or destination')


def mysql_ident(value):
    if not re.fullmatch(r'[a-z][a-z0-9_]*', value):
        raise VerificationError('Unexpected source column identifier')
    return f'`{value}`'


def source_metadata(cursor, allow_absent_archives):
    cursor.execute('SELECT TABLE_NAME, ENGINE, AUTO_INCREMENT FROM information_schema.TABLES '
                   'WHERE TABLE_SCHEMA = DATABASE() AND TABLE_TYPE = %s', ('BASE TABLE',))
    metadata = {name: (engine, next_id) for name, engine, next_id in cursor.fetchall()}
    expected = set(TABLES) - ARCHIVE_TABLES if allow_absent_archives else set(TABLES)
    if set(metadata) != expected:
        raise VerificationError('Source table inventory differs from the baseline. Reconcile every difference before copying.')
    if any(engine != 'InnoDB' for engine, _ in metadata.values()):
        raise VerificationError('The source contains non-InnoDB tables and needs a separately verified snapshot method')
    return metadata


def copy_table(source, target, connection, schema, table, keys, source_next_id):
    source.execute('SELECT COLUMN_NAME FROM information_schema.COLUMNS '
                   'WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = %s', (table,))
    source_columns = {row[0] for row in source.fetchall()}
    target.execute('SELECT column_name, data_type, is_identity FROM information_schema.columns '
                   'WHERE table_schema = %s AND table_name = %s ORDER BY ordinal_position', (schema, table))
    columns_info = target.fetchall()
    columns = [name for name, _, _ in columns_info]
    if set(columns) != source_columns or not set(keys).issubset(source_columns):
        raise VerificationError(f'Column inventory differs for {table}')
    bool_indexes = [i for i, (_, data_type, _) in enumerate(columns_info) if data_type == 'boolean']
    identity = [name for name, _, is_identity in columns_info if is_identity == 'YES']
    if bool(identity) != (source_next_id is not None) or (identity and tuple(identity) != keys):
        raise VerificationError(f'Identity configuration differs for {table}')

    source_order = ', '.join(map(mysql_ident, keys))
    target_order = sql.SQL(', ').join(map(sql.Identifier, keys))
    if table == 'analytics_validation_runs':
        source_order = 'CAST(`id` AS BINARY)'
        target_order = sql.SQL('id COLLATE "C"')
    source.execute(f'SELECT {", ".join(map(mysql_ident, columns))} FROM {mysql_ident(table)} ORDER BY {source_order}')
    qualified = sql.Identifier(schema, table)
    selection = sql.SQL(', ').join(map(sql.Identifier, columns))
    copy = sql.SQL('COPY {} ({}) FROM STDIN').format(qualified, selection)
    source_digest = sha256()
    count = 0
    with target.copy(copy) as writer:
        for batch in batches(source):
            normalized = []
            for row in batch:
                values = list(row)
                for index in bool_indexes:
                    value = values[index]
                    if value is None:
                        continue
                    if isinstance(value, bytes):
                        value = int.from_bytes(value, 'big')
                    if value not in (0, 1):
                        raise VerificationError(f'Unexpected boolean encoding in {table}')
                    values[index] = bool(value)
                normalized.append(values)
                writer.write_row(values)
                count += 1
            digest_rows(source_digest, normalized)

    target_digest = sha256()
    copied_count = 0
    with connection.cursor(name=f'check_{table}') as readback:
        readback.execute(sql.SQL('SELECT {} FROM {} ORDER BY {}').format(selection, qualified, target_order))
        for batch in batches(readback):
            digest_rows(target_digest, batch)
            copied_count += len(batch)
    if count != copied_count or source_digest.digest() != target_digest.digest():
        raise VerificationError(f'Row comparison failed for {table}')

    if identity:
        target.execute(sql.SQL('SELECT COALESCE(MAX({}), 0) + 1 FROM {}').format(sql.Identifier(identity[0]), qualified))
        next_id = max(source_next_id, target.fetchone()[0])
        target.execute(sql.SQL('ALTER TABLE {} ALTER COLUMN {} RESTART WITH {}')
                       .format(qualified, sql.Identifier(identity[0]), sql.Literal(next_id)))
    return count


def engagement_fingerprint(cursor, identifier, columns):
    # Identical rows can tie in this ordering, and NULL ordering differs across engines.
    order = ', '.join(f'{column} IS NULL, {column}' for column in columns)
    cursor.execute(f'SELECT {", ".join(columns)} FROM {identifier} ORDER BY {order}')
    digest = sha256()
    count = 0
    for batch in batches(cursor):
        digest_rows(digest, batch)
        count += len(batch)
    return count, digest.digest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--confirm-empty-destination', action='store_true', required=True)
    parser.add_argument('--allow-absent-archives', action='store_true',
                        help='Require exactly the 13-table source with both archive tables absent')
    args = parser.parse_args()
    schema = os.environ.get('TARGET_PG_SCHEMA', 'public')
    settings = {key: os.environ[f'SOURCE_MYSQL_{key.upper()}'] for key in ('host', 'database', 'user', 'password')}
    settings.update(port=int(os.environ.get('SOURCE_MYSQL_PORT', '3306')), charset='utf8mb4', time_zone='+00:00',
                    ssl_ca=os.environ['SOURCE_MYSQL_CA'], ssl_verify_cert=True, ssl_verify_identity=True)
    with mysql.connector.connect(**settings) as source, psycopg.connect(
            os.environ['TARGET_PG_DSN'], sslmode='verify-full', connect_timeout=10) as target:
        source.start_transaction(isolation_level='REPEATABLE READ', consistent_snapshot=True, readonly=True)
        with source.cursor() as reader, target.cursor() as writer:
            metadata = source_metadata(reader, args.allow_absent_archives)
            writer.execute("SET LOCAL lock_timeout = '5s'")
            writer.execute('SELECT table_name FROM information_schema.tables '
                           'WHERE table_schema = %s AND table_type = %s', (schema, 'BASE TABLE'))
            if {row[0] for row in writer.fetchall()} != set(TABLES):
                raise VerificationError('Destination table inventory differs from the reviewed baseline')
            qualified = [sql.Identifier(schema, name) for name in TABLES]
            writer.execute(sql.SQL('LOCK TABLE {} IN ACCESS EXCLUSIVE MODE').format(sql.SQL(', ').join(qualified)))
            for table, identifier in zip(TABLES, qualified):
                writer.execute(sql.SQL('SELECT EXISTS (SELECT 1 FROM {})').format(identifier))
                if writer.fetchone()[0]:
                    raise VerificationError(f'Destination table {table} already contains data')
            counts = {table: copy_table(reader, writer, target, schema, table, keys, metadata[table][1])
                      for table, keys in TABLES.items() if table in metadata}
            writer.execute('SET CONSTRAINTS ALL IMMEDIATE')
            view = 'verified_worker_engagements'
            source_view = engagement_fingerprint(reader, mysql_ident(view), ENGAGEMENT_COLUMNS)
            target_view = engagement_fingerprint(writer, sql.Identifier(schema, view).as_string(target), ENGAGEMENT_COLUMNS)
            if source_view != target_view:
                raise VerificationError('Verified engagement view results differ from the source')
            writer.execute('SELECT pg_database_size(current_database())')
            database_bytes = writer.fetchone()[0]
        source.rollback()
        target.commit()
    print(json.dumps({'destination_committed': True, 'verified_row_counts': counts,
                      'canonical_hashes_matched': True, 'database_bytes': database_bytes,
                      'verified_engagement_rows': source_view[0],
                      'empty_target_only_tables': sorted(set(TABLES) - set(metadata))}, sort_keys=True))


if __name__ == '__main__':
    try:
        main()
    except VerificationError as failure:
        sys.exit(str(failure))
    except KeyError:
        sys.exit('A required source or destination environment variable is missing')
    except (mysql.connector.Error, psycopg.Error) as failure:
        # Driver messages can include passwords, URLs, row contents, and SQL parameters.
        state = getattr(failure, 'sqlstate', None) or 'unknown'
        sys.exit(f'Database copy stopped. Driver class {type(failure).__name__}, SQLState {state}')
