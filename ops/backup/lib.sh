# Shared checks for the scripts in this directory. Sourced, never run on its own.
# Exit codes: 0 done or dry run, 2 refused and nothing changed, 1 failed after the run started.

umask 077
export LC_ALL=C

UUID_PATTERN='^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$'
SHA_PATTERN='^[0-9a-f]{64}$'
TIME_PATTERN='^[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}$'
COUNT_PATTERN='^[0-9]{1,18}$'

refuse() {
    printf 'refused: %s\n' "$1" >&2
    exit 2
}

fail() {
    printf 'failed: %s\n' "$1" >&2
    exit 1
}

# option_value "$@": prints the value that follows the option in $1.
option_value() {
    [[ $# -ge 2 && -n $2 && $2 != --* ]] || refuse "$1 needs a value"
    printf '%s' "$2"
}

need_tools() {
    local tool
    for tool in "$@"; do
        command -v "$tool" >/dev/null 2>&1 || refuse "$tool is not installed"
    done
}

# Schema names end up inside SQL, so only plain names are accepted.
require_schema_name() {
    [[ $1 =~ ^[A-Za-z0-9_]{1,64}$ ]] || refuse "a schema name may only have letters, digits and _"
}

require_file() {
    [[ -f $1 && -r $1 ]] || refuse "cannot read file: $1"
}

# The option file holds a database password. Only its owner may have any access to it.
require_private_file() {
    require_file "$1"
    [[ ! -L $1 ]] || refuse "must not be a symbolic link: $1"
    [[ $(stat -c '%u' -- "$1") == "$(id -u)" ]] || refuse "must belong to the user who runs this: $1"
    [[ $(stat -c '%a' -- "$1") =~ ^[0-7]?00$ ]] || refuse "must be readable by its owner only (chmod 600): $1"
}

require_private_dir() {
    [[ -d $1 && -w $1 ]] || refuse "not a writable directory: $1"
    [[ $(stat -c '%a' -- "$1") =~ ^[0-7]?00$ ]] || refuse "must be open to its owner only (chmod 700): $1"
}

new_run_id() {
    local id
    if [[ -r /proc/sys/kernel/random/uuid ]]; then
        id=$(</proc/sys/kernel/random/uuid)
    else
        id=$(uuidgen)
    fi
    id=${id,,}
    [[ $id =~ $UUID_PATTERN ]] || refuse "could not create a run ID"
    printf '%s' "$id"
}

utc_now() {
    date -u '+%Y-%m-%d %H:%M:%S'
}

sha256_of() {
    local sum
    sum=$(sha256sum <"$1")
    printf '%s' "${sum%% *}"
}

bytes_of() {
    local size
    size=$(wc -c <"$1")
    printf '%s' "${size//[[:space:]]/}"
}

# Reads a receipt into the associative array RECEIPT and checks every field. A receipt is data, so it is never sourced.
declare -A RECEIPT=()
read_receipt() {
    local line key value
    require_file "$1"
    RECEIPT=()
    while IFS= read -r line || [[ -n $line ]]; do
        [[ $line == *=* ]] || refuse "not a receipt: $1"
        key=${line%%=*}
        value=${line#*=}
        case $key in
            version | run_id | kind | succeeded | started_at | finished_at | archive_sha256 | archive_bytes | \
                counts_sha256 | tables_checked | tables_mismatched) ;;
            *) refuse "unknown field in the receipt" ;;
        esac
        [[ -z ${RECEIPT[$key]+set} ]] || refuse "repeated field in the receipt: $key"
        RECEIPT[$key]=$value
    done <"$1"

    [[ ${RECEIPT[version]-} == 1 ]] || refuse "unsupported receipt version"
    [[ ${RECEIPT[run_id]-} =~ $UUID_PATTERN ]] || refuse "bad run_id in the receipt"
    [[ ${RECEIPT[kind]-} == BACKUP || ${RECEIPT[kind]-} == RESTORE_DRILL ]] || refuse "bad kind in the receipt"
    [[ ${RECEIPT[succeeded]-} == 0 || ${RECEIPT[succeeded]-} == 1 ]] || refuse "bad succeeded in the receipt"
    for key in started_at finished_at; do
        [[ ${RECEIPT[$key]-} =~ $TIME_PATTERN ]] || refuse "bad $key in the receipt"
    done
    for key in archive_sha256 counts_sha256; do
        [[ -z ${RECEIPT[$key]-} || ${RECEIPT[$key]} =~ $SHA_PATTERN ]] || refuse "bad $key in the receipt"
    done
    for key in archive_bytes tables_checked tables_mismatched; do
        [[ -z ${RECEIPT[$key]-} || ${RECEIPT[$key]} =~ $COUNT_PATTERN ]] || refuse "bad $key in the receipt"
    done
}

# write_receipt FILE KIND SUCCEEDED STARTED FINISHED [ARCHIVE_SHA] [ARCHIVE_BYTES] [COUNTS_SHA] [CHECKED] [MISMATCHED]
# Uses RUN_ID. The file appears complete or not at all.
write_receipt() {
    {
        printf 'version=1\nrun_id=%s\nkind=%s\nsucceeded=%s\n' "$RUN_ID" "$2" "$3"
        printf 'started_at=%s\nfinished_at=%s\n' "$4" "$5"
        printf 'archive_sha256=%s\narchive_bytes=%s\ncounts_sha256=%s\n' "${6-}" "${7-}" "${8-}"
        printf 'tables_checked=%s\ntables_mismatched=%s\n' "${9-}" "${10-}"
    } >"$1.part"
    mv -- "$1.part" "$1"
}
