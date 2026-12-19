#!/usr/bin/env bash
# Logical PostgreSQL backup from private AWS RDS to encrypted S3 bucket.
set -euo pipefail

APP_DIR="${APP_DIR:-/opt/bottle-universe}"
set -a
# shellcheck source=/dev/null
source "${APP_DIR}/.env.prod"
# shellcheck source=/dev/null
source "${APP_DIR}/.aws-infra.env"
set +a

STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
OUT_FILE="${APP_DIR}/backups/rds-${STAMP}.dump"
trap 'rm -f "${OUT_FILE}"' EXIT

PGPASSWORD="${DB_PASSWORD}" PGSSLMODE=require pg_dump \
  --format=custom \
  --no-owner \
  --no-privileges \
  -h "${DB_HOST}" \
  -p "${DB_PORT:-5432}" \
  -U "${DB_USERNAME}" \
  -d "${DB_NAME}" \
  -f "${OUT_FILE}"

aws s3 cp "${OUT_FILE}" "s3://${S3_BACKUP_BUCKET}/db-dumps/rds-${STAMP}.dump" \
  --region "${AWS_REGION}" \
  --sse AES256

echo "Uploaded logical RDS backup to s3://${S3_BACKUP_BUCKET}/db-dumps/rds-${STAMP}.dump"
