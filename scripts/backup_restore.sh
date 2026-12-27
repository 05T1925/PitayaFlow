#!/usr/bin/env bash
# PitayaFlow production-ready backup & restore helper (MySQL 8.4 + MinIO).
# Usage:
#   ./scripts/backup_restore.sh backup <output-dir>
#   ./scripts/backup_restore.sh verify <backup-dir>
#   ./scripts/backup_restore.sh restore <backup-dir>   # requires PF_ALLOW_RESTORE=1
set -euo pipefail

MODE="${1:-}"
TARGET_DIR="${2:-}"
if [[ -z "$MODE" || -z "$TARGET_DIR" ]]; then
  echo "Usage: $0 {backup|verify|restore} <directory>" >&2
  exit 2
fi

DB_HOST="${PF_DB_HOST:-127.0.0.1}"
DB_PORT="${PF_DB_PORT:-33761}"
DB_NAME="${PF_DB_NAME:-pitayaflow}"
DB_USER="${PF_DB_USER:-pf_s1}"
DB_PASS="${PF_DB_PASSWORD:-}"
MINIO_ALIAS="${PF_MINIO_ALIAS:-pf_local}"
MINIO_BUCKET="${PF_MINIO_BUCKET:-pf-s1-private}"

case "$MODE" in
  backup)
    mkdir -p "$TARGET_DIR/minio"
    if [[ -z "$DB_PASS" ]]; then
      echo "ERROR: PF_DB_PASSWORD is required for backup" >&2
      exit 1
    fi
    STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
    SQL_FILE="$TARGET_DIR/pitayaflow-${STAMP}.sql.gz"
    echo "[backup] Dumping MySQL ${DB_HOST}:${DB_PORT}/${DB_NAME} -> ${SQL_FILE}"
    MYSQL_PWD="$DB_PASS" mysqldump \
      --host="$DB_HOST" --port="$DB_PORT" --user="$DB_USER" \
      --single-transaction --routines --triggers --set-gtid-purged=OFF \
      "$DB_NAME" | gzip -c > "$SQL_FILE"
    shasum -a 256 "$SQL_FILE" > "${SQL_FILE}.sha256"
    if command -v mc >/dev/null 2>&1; then
      echo "[backup] Mirroring MinIO ${MINIO_ALIAS}/${MINIO_BUCKET} -> ${TARGET_DIR}/minio"
      mc mirror --overwrite "${MINIO_ALIAS}/${MINIO_BUCKET}" "${TARGET_DIR}/minio"
    else
      echo "[backup] WARN: MinIO client 'mc' not installed; skipped object mirror."
    fi
    echo "[backup] DONE: ${TARGET_DIR}"
    ;;
  verify)
    SQL_SHA="$(ls -1 "$TARGET_DIR"/*.sql.gz.sha256 2>/dev/null | tail -n 1 || true)"
    if [[ -z "$SQL_SHA" ]]; then
      echo "ERROR: No *.sql.gz.sha256 archive found in $TARGET_DIR" >&2
      exit 1
    fi
    echo "[verify] Checking SHA-256 integrity of ${SQL_SHA}"
    (cd "$TARGET_DIR" && shasum -a 256 -c "$(basename "$SQL_SHA")")
    echo "[verify] Checking gzip integrity"
    gzip -t "${SQL_SHA%.sha256}"
    echo "[verify] PASS"
    ;;
  restore)
    if [[ "${PF_ALLOW_RESTORE:-0}" != "1" ]]; then
      echo "ERROR: Refusing destructive restore without PF_ALLOW_RESTORE=1" >&2
      exit 1
    fi
    if [[ -z "$DB_PASS" ]]; then
      echo "ERROR: PF_DB_PASSWORD is required for restore" >&2
      exit 1
    fi
    SQL_FILE="$(ls -1 "$TARGET_DIR"/*.sql.gz 2>/dev/null | tail -n 1 || true)"
    if [[ -z "$SQL_FILE" ]]; then
      echo "ERROR: No *.sql.gz found in $TARGET_DIR" >&2
      exit 1
    fi
    echo "[restore] Restoring ${SQL_FILE} into ${DB_HOST}:${DB_PORT}/${DB_NAME}"
    gunzip -c "$SQL_FILE" | MYSQL_PWD="$DB_PASS" mysql \
      --host="$DB_HOST" --port="$DB_PORT" --user="$DB_USER" "$DB_NAME"
    echo "[restore] DONE"
    ;;
  *)
    echo "Unknown mode: $MODE (expected backup|verify|restore)" >&2
    exit 2
    ;;
esac
