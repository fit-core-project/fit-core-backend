#!/usr/bin/env bash
# Proves that an archive can be restored: loads it into a new schema on a separate server, compares the row count of
# every table with the counts taken at backup time, then drops that schema again.
#
# It only ever creates and drops the schema it named itself. It refuses any server that
#   - does not have the marker schema fitcore_drill_server, which an operator creates once on the drill server, or
#   - has a schema with the name of the source database.
# The marker matters: an account with few rights may not see the real schema on a production server.
set -euo pipefail

here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=lib.sh
. "$here/lib.sh"

usage='usage: restore-drill.sh --archive FILE --defaults-file FILE --source-database NAME [--keep] [--execute]'
MARKER=fitcore_drill_server
LIMIT_SECONDS=3600

archive='' defaults='' source='' keep=0 execute=0
while (($#)); do
    case $1 in
        --archive) archive=$(option_value "$@"); shift 2 ;;
        --defaults-file) defaults=$(option_value "$@"); shift 2 ;;
        --source-database) source=$(option_value "$@"); shift 2 ;;
        --keep) keep=1; shift ;;
        --execute) execute=1; shift ;;
        --help) printf '%s\n' "$usage"; exit 0 ;;
        *) refuse "$usage" ;;
    esac
done
[[ -n $archive && -n $defaults && -n $source ]] || refuse "$usage"

need_tools mariadb gpg gzip awk sha256sum stat mktemp
require_schema_name "$source"
[[ ${source,,} != fitcore_drill_* ]] || refuse "the source database cannot be a drill schema"
require_private_file "$defaults"
[[ $archive == *.sql.gz.gpg ]] || refuse "not an archive made by backup.sh: $archive"
require_file "$archive"
base=${archive%.sql.gz.gpg}
counts=$base.counts
require_file "$counts"
[[ -s $counts ]] || refuse "the row counts are empty: $counts"
require_private_dir "$(dirname -- "$archive")"
read_receipt "$base.receipt"
[[ ${RECEIPT[kind]} == BACKUP && ${RECEIPT[succeeded]} == 1 ]] || refuse "the receipt is not from a good backup"
archive_sha=${RECEIPT[archive_sha256]-}
archive_bytes=${RECEIPT[archive_bytes]-}

intact() {
    [[ -n $archive_sha && $(sha256_of "$archive") == "$archive_sha" && $(bytes_of "$archive") == "$archive_bytes" \
        && $(sha256_of "$counts") == "${RECEIPT[counts_sha256]-}" ]]
}

RUN_ID=$(new_run_id)
schema=fitcore_drill_$(date -u '+%Y%m%d%H%M%S')_${RUN_ID%%-*}
receipt=$base.drill-${RUN_ID%%-*}.receipt

if ((!execute)); then
    intact || refuse "the archive or its row counts changed after the backup"
    printf 'dry run: the archive is intact. Would restore it into the new schema %s' "$schema"
    if ((keep)); then printf ' and keep it.\n'; else printf ' and then drop it.\n'; fi
    printf 'no server was contacted. Add --execute to run it.\n'
    exit 0
fi

sql() {
    mariadb --defaults-file="$defaults" --batch --skip-column-names <<<"$1"
}

schemas=$(sql "SELECT LOWER(schema_name) FROM information_schema.schemata") || refuse "cannot list the schemas"
grep -qxF -- "$MARKER" <<<"$schemas" || refuse "this server is not marked as a drill server ($MARKER is missing)"
! grep -qxF -- "${source,,}" <<<"$schemas" || refuse "this server has a schema named $source. Use a separate server."

started=$(utc_now)
started_seconds=$SECONDS
finished_ok=0 created=0 checked='' mismatched=''
work=''
finish() {
    local status=$?
    trap - EXIT
    [[ -z $work ]] || rm -rf -- "$work"
    if ((created && !keep)); then
        sql "DROP DATABASE \`$schema\`" ||
            printf 'WARNING: real member data is still in %s on the drill server. Drop it by hand.\n' "$schema" >&2
    elif ((created && !finished_ok)); then
        printf 'the schema was kept as asked: %s\n' "$schema" >&2
    fi
    if ((!finished_ok)); then
        if write_receipt "$receipt" RESTORE_DRILL 0 "$started" "$(utc_now)" \
            "$archive_sha" "$archive_bytes" '' "$checked" "$mismatched"; then
            printf 'failed: record this run: %s\n' "$receipt" >&2
        else
            printf 'failed: and no receipt could be written.\n' >&2
        fi
        exit 1
    fi
    exit "$status"
}
trap finish EXIT
trap 'exit 1' HUP INT TERM

intact || fail "the archive or its row counts changed after the backup"
work=$(mktemp -d)

# No IF NOT EXISTS: an existing schema is never touched.
sql "CREATE DATABASE \`$schema\` CHARACTER SET utf8mb4"
created=1

# binary-mode turns off the client's own commands and local-infile=0 stops it from sending files, so nothing in an
# archive can run a program or read a file on this host.
gpg --quiet --decrypt -- "$archive" | gzip -dc |
    mariadb --defaults-file="$defaults" --batch --binary-mode --local-infile=0 \
        --default-character-set=utf8mb4 --database="$schema"

sql "SELECT table_name FROM information_schema.tables WHERE table_schema = '$schema' AND table_type = 'BASE TABLE'" \
    >"$work/tables"
while IFS= read -r table; do
    [[ $table =~ ^[A-Za-z0-9_]{1,64}$ ]] || fail "unexpected table name in the archive"
    rows=$(sql "SELECT COUNT(*) FROM \`$schema\`.\`$table\`")
    printf '%s\t%s\n' "$table" "$rows"
done <"$work/tables" >"$work/restored"

# A table missing on either side is a mismatch too. Only table names and counts are printed.
result=$(awk -F '\t' '
    FNR == NR { want[$1] = $2; next }
    { got[$1] = $2 }
    END {
        for (table in want) {
            checked++
            if (!(table in got) || got[table] != want[table]) {
                mismatched++
                found = (table in got) ? got[table] : "missing"
                printf("mismatch: %s backup=%s restored=%s\n", table, want[table], found) > "/dev/stderr"
            }
        }
        for (table in got) if (!(table in want)) {
            checked++
            mismatched++
            printf("mismatch: %s backup=missing restored=%s\n", table, got[table]) > "/dev/stderr"
        }
        print checked + 0, mismatched + 0
    }' "$counts" "$work/restored")
read -r checked mismatched <<<"$result"
((mismatched == 0 && checked > 0)) || fail "$mismatched of $checked tables do not match"

finished=$(utc_now)
took=$((SECONDS - started_seconds))
if ((!keep)); then
    sql "DROP DATABASE \`$schema\`" || fail "the restored schema could not be dropped"
    created=0
fi
write_receipt "$receipt" RESTORE_DRILL 1 "$started" "$finished" \
    "$archive_sha" "$archive_bytes" '' "$checked" "$mismatched"
finished_ok=1
printf 'done: %s tables match, %s seconds.\nrecord this run: %s\n' "$checked" "$took" "$receipt"
((took <= LIMIT_SECONDS)) || printf 'WARNING: this is over the target of %s seconds.\n' "$LIMIT_SECONDS" >&2
if ((keep)); then printf 'the schema was kept as asked: %s\n' "$schema"; fi
