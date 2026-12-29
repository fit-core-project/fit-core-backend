#!/usr/bin/env bash
# Dumps one schema into an encrypted archive. Reads the database and never changes it.
#
# The dump goes straight from mariadb-dump into gpg, so no readable copy ever reaches the disk. This host only needs the
# public key: it can make archives but cannot open them.
#
# Every row is its own INSERT, which lets the row counts come from the dump itself. They therefore belong to exactly the
# same snapshot as the data, even while the application keeps writing.
set -euo pipefail

here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=lib.sh
. "$here/lib.sh"

usage='usage: backup.sh --defaults-file FILE --database NAME --recipient-file FILE --out-dir DIR [--execute]'
# Room that must remain free on the disk beyond the size of the data.
SPARE_KIB=1048576

defaults='' database='' recipient='' out='' execute=0
while (($#)); do
    case $1 in
        --defaults-file) defaults=$(option_value "$@"); shift 2 ;;
        --database) database=$(option_value "$@"); shift 2 ;;
        --recipient-file) recipient=$(option_value "$@"); shift 2 ;;
        --out-dir) out=$(option_value "$@"); shift 2 ;;
        --execute) execute=1; shift ;;
        --help) printf '%s\n' "$usage"; exit 0 ;;
        *) refuse "$usage" ;;
    esac
done
[[ -n $defaults && -n $database && -n $recipient && -n $out ]] || refuse "$usage"

need_tools mariadb mariadb-dump gpg gzip awk sort sha256sum stat df flock mktemp
require_schema_name "$database"
require_private_file "$defaults"
require_private_dir "$out"
require_file "$recipient"
grep -q 'BEGIN PGP PUBLIC KEY BLOCK' -- "$recipient" || refuse "not an armored public key: $recipient"
! grep -q 'PRIVATE KEY' -- "$recipient" || refuse "the backup host must not hold the private key: $recipient"

RUN_ID=$(new_run_id)
base=$out/$database-$(date -u '+%Y%m%dT%H%M%SZ')-${RUN_ID%%-*}
archive=$base.sql.gz.gpg

if ((!execute)); then
    printf 'dry run: would dump schema %s to %s\n' "$database" "$archive"
    printf 'nothing was read from the database and nothing was written. Add --execute to run it.\n'
    exit 0
fi

exec 9>"$out/.lock"
flock -n 9 || refuse "another backup is running in $out"

size_query="SELECT CEIL(COALESCE(SUM(data_length), 0) / 1024) FROM information_schema.tables
    WHERE table_schema = '$database'"
data_kib=$(mariadb --defaults-file="$defaults" --batch --skip-column-names <<<"$size_query") ||
    refuse "cannot read the size of the schema"
[[ $data_kib =~ $COUNT_PATTERN && $data_kib -gt 0 ]] || refuse "the schema is empty or not visible to this account"
free_kib=$(df -Pk -- "$out" | awk 'NR == 2 { print $4 }')
[[ $free_kib =~ $COUNT_PATTERN ]] || refuse "cannot read the free space of $out"
((free_kib >= data_kib + SPARE_KIB)) || refuse "not enough free space in $out"

started=$(utc_now)
finished_ok=0
keys=''
finish() {
    local status=$?
    trap - EXIT
    [[ -z $keys ]] || rm -rf -- "$keys"
    if ((!finished_ok)); then
        rm -f -- "$archive.part" "$base.counts.part" "$archive" "$base.counts"
        if write_receipt "$base.receipt" BACKUP 0 "$started" "$(utc_now)"; then
            printf 'failed: no archive was kept. Record this run: %s\n' "$base.receipt" >&2
        else
            printf 'failed: no archive was kept, and no receipt could be written either.\n' >&2
        fi
        exit 1
    fi
    exit "$status"
}
trap finish EXIT
trap 'exit 1' HUP INT TERM

# An empty key directory: only the given public key can be used, never one from the user's own keyring.
keys=$(mktemp -d)

# Without DROP TABLE, loading an archive over existing tables fails instead of replacing them.
mariadb-dump --defaults-file="$defaults" --single-transaction --quick --skip-lock-tables \
    --skip-extended-insert --no-autocommit --skip-add-drop-table --hex-blob --no-tablespaces \
    --default-character-set=utf8mb4 "$database" |
    COUNTS=$base.counts.part awk '
        { print }
        /^CREATE TABLE `/ { rows[substr($0, 15, index(substr($0, 15, 65), "`") - 1)] += 0; next }
        /^INSERT INTO `/ { rows[substr($0, 14, index(substr($0, 14, 65), "`") - 1)]++; next }
        { completed = ($0 ~ /^-- Dump completed/) }
        END {
            if (!completed) exit 3
            counts = ENVIRON["COUNTS"]
            for (table in rows) printf("%s\t%d\n", table, rows[table]) > counts
        }' |
    gzip -c |
    gpg --homedir "$keys" --batch --no-tty --quiet --trust-model always --recipient-file "$recipient" \
        --compress-algo none --output "$archive.part" --encrypt

[[ -s $archive.part && -s $base.counts.part ]] || fail "the dump has no tables"
sort -o "$base.counts" -- "$base.counts.part"
rm -f -- "$base.counts.part"
mv -- "$archive.part" "$archive"
write_receipt "$base.receipt" BACKUP 1 "$started" "$(utc_now)" \
    "$(sha256_of "$archive")" "$(bytes_of "$archive")" "$(sha256_of "$base.counts")"
finished_ok=1
printf 'done: %s\nrecord this run: %s\n' "$archive" "$base.receipt"
