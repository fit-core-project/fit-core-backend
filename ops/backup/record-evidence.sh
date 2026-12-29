#!/usr/bin/env bash
# Records one receipt of backup.sh or restore-drill.sh in operations_evidence, where the admin console reads it.
# Adds one row and nothing else. The account needs INSERT on that one table only.
set -euo pipefail

here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=lib.sh
. "$here/lib.sh"

usage='usage: record-evidence.sh --receipt FILE --defaults-file FILE --database NAME [--execute]'

receipt='' defaults='' database='' execute=0
while (($#)); do
    case $1 in
        --receipt) receipt=$(option_value "$@"); shift 2 ;;
        --defaults-file) defaults=$(option_value "$@"); shift 2 ;;
        --database) database=$(option_value "$@"); shift 2 ;;
        --execute) execute=1; shift ;;
        --help) printf '%s\n' "$usage"; exit 0 ;;
        *) refuse "$usage" ;;
    esac
done
[[ -n $receipt && -n $defaults && -n $database ]] || refuse "$usage"

need_tools mariadb stat
require_schema_name "$database"
require_private_file "$defaults"
read_receipt "$receipt"

# read_receipt has checked every value against a pattern without quotes or backslashes, so quoting them is safe.
text_or_null() {
    if [[ -n ${RECEIPT[$1]-} ]]; then printf "'%s'" "${RECEIPT[$1]}"; else printf 'NULL'; fi
}
number_or_null() {
    printf '%s' "${RECEIPT[$1]:-NULL}"
}

statement="INSERT INTO operations_evidence (run_id, kind, succeeded, started_at, finished_at, archive_sha256,\
 archive_bytes, tables_checked, tables_mismatched) VALUES ($(text_or_null run_id), $(text_or_null kind),\
 $(number_or_null succeeded), $(text_or_null started_at), $(text_or_null finished_at), $(text_or_null archive_sha256),\
 $(number_or_null archive_bytes), $(number_or_null tables_checked), $(number_or_null tables_mismatched));"

if ((!execute)); then
    printf 'dry run: would run on schema %s:\n%s\nno server was contacted. Add --execute to run it.\n' \
        "$database" "$statement"
    exit 0
fi

# Strict mode: a wrong value must be refused, not adjusted.
mariadb --defaults-file="$defaults" --batch --database="$database" \
    <<<"SET SESSION sql_mode = CONCAT_WS(',', NULLIF(@@sql_mode, ''), 'STRICT_ALL_TABLES'); $statement" ||
    fail "the run was not recorded. It may be recorded already, or its values were refused."
printf 'done: recorded %s\n' "${RECEIPT[run_id]}"
