#!/usr/bin/env bash
# Tests the scripts in this directory. Needs no database, no network and no key: mariadb, mariadb-dump, gpg, df and
# flock are replaced by small fakes, all data is made up, and everything happens in one temporary directory.
# What the fakes cannot show, a real server and a real key, is the rehearsal in RUNBOOK.md section 3.
#
# usage: bash ops/backup/test.sh
set -uo pipefail

here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
root=$(mktemp -d) || exit 1
trap 'rm -rf -- "$root"' EXIT

passed=0 failed=0
check() { # check NAME COMMAND...
    local name=$1
    shift
    if "$@"; then
        passed=$((passed + 1))
    else
        failed=$((failed + 1))
        printf 'FAILED: %s\n' "$name" >&2
        [[ ! -s $root/output ]] || sed 's/^/    /' "$root/output" >&2
    fi
}

# ---------------------------------------------------------------- fakes

bin=$root/bin
mkdir -p "$bin"

# A server is a directory: one directory per schema, one file per table, one line per row.
cat >"$bin/mariadb" <<'FAKE'
#!/usr/bin/env bash
set -euo pipefail
printf 'mariadb %s\n' "$*" >>"$FAKE/calls"
[[ $1 == --defaults-file=* ]] || { echo 'the option file must come first' >&2; exit 1; }
into=''
for argument in "$@"; do [[ $argument != --database=* ]] || into=${argument#*=}; done
name_in() { sed -E "s/.*$1.*/\\1/" <<<"$sql"; }
if [[ " $* " == *' --binary-mode '* ]]; then
    [[ -d $FAKE/server/$into ]] || exit 1
    awk -v dir="$FAKE/server/$into" '
        /^CREATE TABLE `/ { split($0, part, "`"); printf "" > (dir "/" part[2]) }
        /^INSERT INTO `/ { split($0, part, "`"); print "row" > (dir "/" part[2]) }'
    exit
fi
sql=$(cat)
printf '%s\n' "$sql" >>"$FAKE/sql"
case $sql in
    *'SUM(data_length)'*) echo "${FAKE_DATA_KIB-64}" ;;
    *information_schema.schemata*) ls "$FAKE/server" ;;
    'CREATE DATABASE'*) mkdir "$FAKE/server/$(name_in '`([^`]+)`')" ;;
    'DROP DATABASE'*) [[ -z ${FAKE_DROP_FAILS-} ]] && rm -r "$FAKE/server/$(name_in '`([^`]+)`')" ;;
    *information_schema.tables*) ls "$FAKE/server/$(name_in "table_schema = '([^']+)'")" ;;
    'SELECT COUNT(*)'*) wc -l <"$FAKE/server/$(name_in '`([^`]+)`\.`[^`]+`')/$(name_in '`[^`]+`\.`([^`]+)`')" ;;
    *'INSERT INTO operations_evidence'*)
        run=$(name_in "VALUES \\('([^']+)'")
        ! grep -qxF -- "$run" "$FAKE/recorded" 2>/dev/null || { echo 'Duplicate entry' >&2; exit 1; }
        echo "$run" >>"$FAKE/recorded"
        ;;
    *) echo "unexpected SQL: $sql" >&2; exit 1 ;;
esac
FAKE

cat >"$bin/mariadb-dump" <<'FAKE'
#!/usr/bin/env bash
printf 'mariadb-dump %s\n' "$*" >>"$FAKE/calls"
cat "$FAKE/dump"
exit "${FAKE_DUMP_STATUS-0}"
FAKE

# Not encryption. It only makes the text unreadable to grep, so that a readable copy left on the disk is noticed.
cat >"$bin/gpg" <<'FAKE'
#!/usr/bin/env bash
set -euo pipefail
printf 'gpg %s\n' "$*" >>"$FAKE/calls"
if [[ " $* " == *' --encrypt '* ]]; then
    while [[ $1 != --output ]]; do shift; done
    base64 >"$2"
else
    [[ -z ${FAKE_KEY_MISSING-} ]] || { echo 'No secret key' >&2; exit 2; }
    base64 -d <"${!#}"
fi
FAKE

cat >"$bin/df" <<'FAKE'
#!/usr/bin/env bash
printf 'Filesystem 1024-blocks Used Available Capacity Mounted on\nfake 9 9 %s 1%% /\n' "${FAKE_FREE_KIB-9000000}"
FAKE

cat >"$bin/flock" <<'FAKE'
#!/usr/bin/env bash
exit "${FAKE_LOCK_STATUS-0}"
FAKE

# Git Bash on Windows cannot set Unix permissions and has no kernel UUID. Only there, these two are faked as well.
: >"$root/modes"
touch "$root/probe"
chmod 600 "$root/probe"
real_modes=1
if [[ $(stat -c '%a' "$root/probe") != 600 ]]; then
    real_modes=0
    cat >"$bin/stat" <<'FAKE'
#!/usr/bin/env bash
if [[ $2 == %u ]]; then id -u; else awk -v path="${!#}" '$2 == path { mode = $1 } END { print mode }' "$FAKE_MODES"; fi
FAKE
fi
if [[ ! -r /proc/sys/kernel/random/uuid ]] && ! command -v uuidgen >/dev/null 2>&1; then
    cat >"$bin/uuidgen" <<'FAKE'
#!/usr/bin/env bash
od -An -N16 -tx1 /dev/urandom | tr -d ' \n' | sed -E 's/(.{8})(.{4})(.{4})(.{4})(.{12})/\1-\2-\3-\4-\5/'
FAKE
fi
chmod +x "$bin"/*
export PATH="$bin:$PATH" FAKE_MODES="$root/modes"

set_mode() {
    chmod "$1" "$2"
    ((real_modes)) || printf '%s %s\n' "$1" "$2" >>"$root/modes"
}

# ---------------------------------------------------------------- helpers

# A clean world for each test: a drill server, an option file, a public key, an output directory and a dump of three
# tables with 2, 1 and 0 rows. One value contains text that looks like a dump line.
fresh() {
    unset FAKE_DATA_KIB FAKE_DUMP_STATUS FAKE_KEY_MISSING FAKE_FREE_KIB FAKE_LOCK_STATUS FAKE_DROP_FAILS
    world=$(mktemp -d "$root/world.XXXXXX")
    export FAKE=$world
    out=$world/out
    mkdir -p "$world/server/fitcore_drill_server" "$out"
    set_mode 700 "$out"
    printf '[client]\nuser=synthetic\npassword=synthetic-password\n' >"$world/client.cnf"
    set_mode 600 "$world/client.cnf"
    printf -- '-----BEGIN PGP PUBLIC KEY BLOCK-----\nsynthetic\n' >"$world/public.asc"
    : >"$world/calls"
    : >"$world/sql"
    cat >"$world/dump" <<'DUMP'
-- MariaDB dump 10.19
CREATE TABLE `users` (
  `id` bigint(20) NOT NULL
);
INSERT INTO `users` VALUES (1,'synthetic-member-one');
INSERT INTO `users` VALUES (2,'a\nINSERT INTO `users` VALUES (3)');
CREATE TABLE `consents` (
  `id` bigint(20) NOT NULL
);
INSERT INTO `consents` VALUES (1);
CREATE TABLE `empty_table` (
  `id` bigint(20) NOT NULL
);
-- Dump completed on 2026-12-29  3:00:00
DUMP
}

run() { # run SCRIPT ARGUMENTS...: sets status and keeps the output
    local script=$1
    shift
    bash "$here/$script" "$@" >"$root/output" 2>&1 </dev/null
    status=$?
}
backup() {
    run backup.sh --defaults-file "$world/client.cnf" --database fitcore --recipient-file "$world/public.asc" \
        --out-dir "$out" "$@"
}
drill() {
    run restore-drill.sh --archive "$archive" --defaults-file "$world/client.cnf" --source-database fitcore "$@"
}
record() {
    run record-evidence.sh --receipt "$receipt" --defaults-file "$world/client.cnf" --database fitcore "$@"
}
backed_up() { # a good backup to start from
    fresh
    backup --execute
    archive=$(only '*.sql.gz.gpg')
    receipt=$(only '*.receipt')
    : >"$world/calls"
    : >"$world/sql"
}

only() { find "$out" -name "$1" ! -name '*.drill-*'; }
drill_receipt() { find "$out" -name '*.drill-*.receipt'; }
exits() { [[ $status -eq $1 ]] || { printf 'exit code %s instead of %s\n' "$status" "$1" >&2; return 1; }; }
says() { grep -qF -- "$1" "$root/output"; }
has() { grep -qxF -- "$2" "$1"; }
no_calls() { [[ ! -s $world/calls ]]; }
empty_out() { [[ -z $(find "$out" -type f ! -name .lock) ]]; }
schemas_left() { [[ $(ls "$world/server" | tr '\n' ' ') == "$1" ]]; }
counts_are() { [[ $(cat "$(only '*.counts')") == "$1" ]]; }
no_readable_copy() { ! grep -rqa 'synthetic-member' "$out"; }
no_password_in_calls() { ! grep -q 'synthetic-password' "$world/calls"; }
only_drops_drills() { ! grep 'DROP' "$world/sql" | grep -qvE '^DROP DATABASE `fitcore_drill_[0-9]{14}_[0-9a-f]{8}`$'; }
sql_has() { grep -qF -- "$1" "$world/sql"; }
same_text() { [[ $1 == "$2" ]]; }

# ---------------------------------------------------------------- backup.sh

fresh
backup
check 'backup dry run passes' exits 0
check 'backup dry run calls nothing' no_calls
check 'backup dry run writes nothing' empty_out

fresh
backup --execute
check 'backup succeeds' exits 0
check 'counts come from the dump, text inside values is not counted' \
    counts_are $'consents\t1\nempty_table\t0\nusers\t2'
check 'no readable copy on the disk' no_readable_copy
check 'no password in arguments' no_password_in_calls
receipt=$(only '*.receipt')
archive=$(only '*.sql.gz.gpg')
check 'receipt: kind' has "$receipt" 'kind=BACKUP'
check 'receipt: succeeded' has "$receipt" 'succeeded=1'
check 'receipt: checksum' has "$receipt" "archive_sha256=$(sha256sum <"$archive" | cut -d' ' -f1)"
check 'receipt: size' has "$receipt" "archive_bytes=$(wc -c <"$archive" | tr -d ' ')"
check 'the archive holds the whole dump' same_text "$(base64 -d <"$archive" | gzip -dc)" "$(cat "$world/dump")"
check 'no unfinished file is left' same_text "$(find "$out" -name '*.part')" ''

fresh
export FAKE_DUMP_STATUS=2
backup --execute
check 'a failing dump fails the backup' exits 1
check 'a failing dump leaves no archive' same_text "$(only '*.gpg*')$(only '*.counts*')" ''
check 'a failing dump leaves a failure receipt' has "$(only '*.receipt')" 'succeeded=0'

fresh
sed -i '/Dump completed/d' "$world/dump"
backup --execute
check 'a cut-off dump fails the backup' exits 1
check 'a cut-off dump leaves no archive' same_text "$(only '*.gpg*')$(only '*.counts*')" ''

fresh
printf -- '-- Dump completed\n' >"$world/dump"
backup --execute
check 'a dump without tables fails the backup' exits 1

fresh
export FAKE_FREE_KIB=100
backup --execute
check 'a nearly full disk is refused' exits 2
check 'a nearly full disk: nothing written' empty_out

fresh
export FAKE_DATA_KIB=0
backup --execute
check 'an empty or invisible schema is refused' exits 2

fresh
export FAKE_LOCK_STATUS=1
backup --execute
check 'a second backup at the same time is refused' exits 2
check 'a second backup: nothing written' empty_out

fresh
set_mode 644 "$world/client.cnf"
backup --execute
check 'an option file others can read is refused' exits 2
check 'an option file others can read: nothing called' no_calls

fresh
set_mode 755 "$out"
backup --execute
check 'an output directory others can open is refused' exits 2

fresh
if ln -s "$world/client.cnf" "$world/link.cnf" 2>/dev/null && [[ -L $world/link.cnf ]]; then
    run backup.sh --defaults-file "$world/link.cnf" --database fitcore --recipient-file "$world/public.asc" \
        --out-dir "$out" --execute
    check 'a symbolic link as option file is refused' exits 2
fi

fresh
printf -- '-----BEGIN PGP PRIVATE KEY BLOCK-----\n' >>"$world/public.asc"
backup --execute
check 'a private key on the backup host is refused' exits 2

fresh
for name in 'fit-core' 'a b' '`x`' "x';--"; do
    run backup.sh --defaults-file "$world/client.cnf" --database "$name" --recipient-file "$world/public.asc" \
        --out-dir "$out" --execute
    check "schema name is refused: $name" exits 2
done
run backup.sh --database --execute
check 'a missing value is refused' exits 2
backup --force
check 'an unknown option is refused' exits 2
check 'bad arguments: nothing called' no_calls

# ---------------------------------------------------------------- restore-drill.sh

backed_up
drill
check 'drill dry run passes' exits 0
check 'drill dry run contacts no server' no_calls
check 'drill dry run writes nothing' same_text "$(drill_receipt)" ''

backed_up
drill --execute
check 'drill succeeds' exits 0
check 'drill receipt: kind' has "$(drill_receipt)" 'kind=RESTORE_DRILL'
check 'drill receipt: succeeded' has "$(drill_receipt)" 'succeeded=1'
check 'drill receipt: tables checked' has "$(drill_receipt)" 'tables_checked=3'
check 'drill receipt: no mismatch' has "$(drill_receipt)" 'tables_mismatched=0'
check 'drill receipt: same archive as the backup' \
    has "$(drill_receipt)" "$(grep '^archive_sha256=' "$receipt")"
check 'drill receipt: its own run' same_text "$(grep -cxF -- "$(grep '^run_id=' "$receipt")" "$(drill_receipt)")" 0
check 'drill removes its schema and nothing else' schemas_left 'fitcore_drill_server '
check 'drill only drops its own schema' only_drops_drills
check 'drill: no password in arguments' no_password_in_calls

backed_up
drill --execute --keep
check 'drill --keep succeeds' exits 0
check 'drill --keep never drops' same_text "$(grep -c DROP "$world/sql")" 0

backed_up
mkdir "$world/server/fitcore"
drill --execute
check 'a server with the source schema is refused' exits 2
check 'a server with the source schema: nothing created or dropped' schemas_left 'fitcore fitcore_drill_server '

backed_up
rmdir "$world/server/fitcore_drill_server"
drill --execute
check 'a server without the marker is refused' exits 2
check 'a server without the marker: nothing created' schemas_left ''

backed_up
printf 'x' >>"$archive"
drill
check 'dry run refuses a changed archive' exits 2
drill --execute
check 'drill fails on a changed archive' exits 1
check 'a changed archive is never loaded' schemas_left 'fitcore_drill_server '
check 'a changed archive leaves a failure receipt' has "$(drill_receipt)" 'succeeded=0'

backed_up
printf 'users\t9\n' >"$(only '*.counts')"
drill --execute
check 'drill fails on changed counts' exits 1

# The next three archives are intact but do not hold what the counts say.
mismatch() { # mismatch NAME CHECKED
    local sum
    sum=$(sha256sum <"$(only '*.counts')" | cut -d' ' -f1)
    sed -i "s/^counts_sha256=.*/counts_sha256=$sum/" "$receipt"
    drill --execute
    check "$1: fails" exits 1
    check "$1: one table differs" has "$(drill_receipt)" 'tables_mismatched=1'
    check "$1: tables checked" has "$(drill_receipt)" "tables_checked=$2"
    check "$1: failure receipt" has "$(drill_receipt)" 'succeeded=0'
    check "$1: schema removed" schemas_left 'fitcore_drill_server '
}
backed_up
sed -i $'s/^users\t2$/users\t3/' "$(only '*.counts')"
mismatch 'a missing row' 3
check 'a missing row: the table is named' says 'mismatch: users backup=3 restored=2'
backed_up
printf 'workouts\t0\n' >>"$(only '*.counts')"
mismatch 'a missing table' 4
backed_up
sed -i '/^empty_table/d' "$(only '*.counts')"
mismatch 'an extra table' 3

backed_up
export FAKE_KEY_MISSING=1
drill --execute
check 'drill fails without the private key' exits 1
check 'drill without the private key: schema removed' schemas_left 'fitcore_drill_server '

backed_up
export FAKE_DROP_FAILS=1
drill --execute
check 'a schema that cannot be dropped fails the drill' exits 1
check 'a schema that cannot be dropped is reported' says 'real member data is still in fitcore_drill_'

backed_up
sed -i 's/^succeeded=1$/succeeded=0/' "$receipt"
drill --execute
check 'the archive of a failed backup is refused' exits 2

# ---------------------------------------------------------------- record-evidence.sh

backed_up
record
check 'record dry run passes' exits 0
check 'record dry run contacts no server' no_calls
check 'record dry run shows the statement' says 'INSERT INTO operations_evidence'
record --execute
check 'record succeeds' exits 0
check 'record writes the backup' sql_has "'BACKUP', 1,"
check 'record writes what a backup has no value for as NULL' sql_has ', NULL, NULL);'
check 'record uses strict mode' sql_has 'STRICT_ALL_TABLES'
record --execute
check 'the same run twice is refused by the table' exits 1

backed_up
drill --execute
receipt=$(drill_receipt)
record --execute
check 'record accepts a drill' exits 0
check 'record writes the drill' sql_has "'RESTORE_DRILL', 1,"
check 'record writes the table counts' sql_has ', 3, 0);'

fresh
export FAKE_DUMP_STATUS=2
backup --execute
receipt=$(only '*.receipt')
record --execute
check 'record accepts a failed run' exits 0
check 'record writes a failed run' sql_has ', NULL, NULL, NULL, NULL);'

while IFS= read -r change; do
    backed_up
    sed -i "$change" "$receipt"
    record --execute
    check "receipt is refused after: $change" exits 2
    check "nothing is sent after: $change" no_calls
done <<'CHANGES'
s/^kind=.*/kind=BACKUP'); DROP TABLE users; --/
s/^kind=.*/kind=OTHER/
s/^succeeded=.*/succeeded=2/
s/^run_id=.*/run_id=1/
s/^finished_at=.*/finished_at=NOW()/
s/^archive_sha256=.*/archive_sha256=abc/
s/^archive_bytes=.*/archive_bytes=1 OR 1=1/
s/^tables_checked=.*/tables_checked=-1/
s/^version=.*/version=2/
s/^version=1$/version=1\nhost=server/
s/^version=1$/version=1\nversion=1/
/^run_id=/d
CHANGES

printf '%s passed, %s failed\n' "$passed" "$failed"
((failed == 0))
