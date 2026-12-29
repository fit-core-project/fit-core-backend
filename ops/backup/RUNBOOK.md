# Backup and restore runbook

Nothing in this directory has been run against a real server yet. Do section 3 before the first production backup.

| File | What it does | Changes |
| --- | --- | --- |
| `backup.sh` | Dumps one schema into an encrypted archive | New files in the output directory |
| `restore-drill.sh` | Restores an archive on a separate server and compares every table's row count | A schema it creates and drops there |
| `record-evidence.sh` | Records a receipt, so the admin console shows it | One new row in `operations_evidence` |
| `lib.sh` | Checks shared by the three | |
| `test.sh` | Tests them with fakes: `bash ops/backup/test.sh` | A temporary directory |

- Without `--execute` each script only checks its input and prints what it would do. Always do that first.
- Exit codes: `0` done or dry run passed, `2` refused and nothing changed, `1` failed after it started.
- One backup makes three files with the same name: `.sql.gz.gpg` (the archive), `.counts` (rows per table) and
  `.receipt`. Keep them together. The last two hold no member data.

## 1. Rules

1. **The private key never goes on the database server.** That server can make archives but cannot open them.
2. Keep two copies of the private key offline, in different places. Without it every archive is worthless.
3. Never put a password in a command, a variable or this repository. Use an option file with mode 600.
4. Never decrypt an archive to a file. The commands here stream it.
5. Never run a drill on the production server. The script refuses, and its account must not exist there.
6. An archive on the server it came from is not a backup yet. Copy it to another machine every time.

## 2. Set up once

**Key**, on an offline computer. Use a passphrase. Only `backup-public.asc` goes to the database server.

```
gpg --quick-generate-key "FitCore backup" rsa4096 encrypt 2y
gpg --armor --export "FitCore backup" > backup-public.asc
```

When the key is replaced, keep the old private key until the last archive made with it is deleted.

**Accounts.** One per script, each with its own option file. Create them with a password first, in the MariaDB client.

```sql
-- database server
GRANT SELECT, SHOW VIEW, TRIGGER ON fitcore.* TO 'fitcore_backup'@'localhost';
GRANT INSERT ON fitcore.operations_evidence TO 'fitcore_evidence'@'localhost';

-- drill server only
CREATE DATABASE fitcore_drill_server;
GRANT ALL PRIVILEGES ON `fitcore\_drill\_%`.* TO 'fitcore_drill'@'localhost';
```

Replace `fitcore` with the real schema name. Grant the backup account the whole schema: a table it cannot see is missing
from the archive **and** from the counts, so no drill would notice.

`fitcore_drill_server` is an empty schema that marks the server as safe for drills. Never create it in production.

**Option file**, for example `/etc/fitcore/backup.cnf`, owned by the user who runs the script, mode 600:

```
[client]
user=fitcore_backup
password=...
socket=/run/mysqld/mysqld.sock
```

**Software.** bash 4 or newer, MariaDB client tools with `mariadb-dump`, GnuPG 2.1.14 or newer, gzip, coreutils and
`flock`. The drill server should run the same MariaDB version as production.

## 3. Rehearse with made-up data

On a machine that has never held real data, with a schema that has only synthetic accounts:

1. Run `bash ops/backup/test.sh`. Every line must pass.
2. Do sections 4, 5 and 6 with a throwaway key.
3. Delete one row from a restored copy (`--keep`), and compare by hand that the counts differ.
4. Run a drill with a different private key. It must fail and leave no schema behind.

## 4. Back up, every day

Do not deploy during a backup: a migration that changes a table in the middle can spoil the snapshot.

```
ops/backup/backup.sh --defaults-file /etc/fitcore/backup.cnf --database fitcore \
  --recipient-file /etc/fitcore/backup-public.asc --out-dir /var/backups/fitcore
```

Add `--execute` when the dry run is right. Then:

1. Copy the three files to another machine and compare the checksum there: `sha256sum FILE.sql.gz.gpg` must equal
   `archive_sha256` in the receipt.
2. Record the receipt (section 6), **also after a failure**. A failed run leaves a receipt and no archive.

The console turns `CRITICAL` when the last good backup is over 26 hours old, so a daily run has two hours to spare.

## 5. Restore drill, at least every 30 days

Copy the three files to the drill server, into a directory with mode 700. Make the private key available there only for
the drill, and remove it afterwards.

```
ops/backup/restore-drill.sh --archive /srv/drill/FILE.sql.gz.gpg \
  --defaults-file /etc/fitcore/drill.cnf --source-database fitcore
```

Add `--execute` when the dry run is right. It passes when every table exists on both sides with the same number of rows.
The target is 60 minutes; a slower drill still passes, but the console shows `WARNING`.

- `mismatch: TABLE backup=N restored=M` names what differs. Keep the archive, and make a new backup and drill today.
- `WARNING: real member data is still in ...` means the schema could not be dropped. Drop exactly that one by hand.
- `--keep` leaves the schema for a closer look. It holds real member data: drop it the same day.

## 6. Record the result

On the database server, with the receipt that the run printed. For a drill, copy its `.drill-….receipt` back first.

```
ops/backup/record-evidence.sh --receipt FILE.receipt \
  --defaults-file /etc/fitcore/evidence.cnf --database fitcore
```

Add `--execute` when the statement is right. The same run cannot be recorded twice. Rows are never changed or deleted.

## 7. A real recovery

The scripts do not do this. One person runs it, a second one checks each step. The old server stays untouched.

1. Stop the application, and keep it stopped until step 7. Write down the time.
2. Prepare a **new** server. Never restore over the old schema: archives have no `DROP TABLE`, so it would fail halfway.
3. Take the newest archive whose checksum matches its receipt. If there is time, drill it first (section 5).
4. Create an empty schema and load the archive. `pipefail` matters: without it a broken archive can look fine.

   ```
   set -o pipefail
   gpg --quiet --decrypt FILE.sql.gz.gpg | gzip -dc | mariadb --defaults-file=/etc/fitcore/restore.cnf \
     --binary-mode --local-infile=0 --default-character-set=utf8mb4 --database=fitcore
   ```

5. Compare the row count of every table with the `.counts` file.
6. **Undo what the backup brought back**, before anyone can sign in. Everything after the backup is gone, including:
   - *Sign-outs and role changes.* Set a new `jwt.secret`, so that every older token stops working.
   - *Withdrawals, suspensions, revoked roles, consent withdrawals, ended connections and shares.* Repeat them from the
     old database if it can still be read, otherwise from the application log and support requests. A person who
     withdrew must not come back.
   - *AI usage.* Calls made after the backup are not in the ledger. Start with `ai.paid.global-per-day=0`, compare with
     the provider's own usage page, and only then open it again.
7. Start the application with the same version as before the failure, or a newer one. An older one may not work with the
   schema. Check sign-in, one trainer screen and `GET /api/trainer/admin/operations`, then switch traffic.
8. Make a new backup at once. Keep the old server until a drill of that backup has passed.

People may lose up to one day of records. Tell them so.

## 8. How long to keep archives

Proposal: 14 daily archives, on both machines, then delete all three files of a run together.

**The owner has to decide this.** Accounts are erased 30 days after withdrawal, but an archive made before that still
holds them. With 14 days, withdrawn data can exist for up to 44 days. The privacy notice must say so, or the period must
be shorter. Nothing deletes archives automatically.

## 9. What this does not cover

- The console shows what was recorded. It cannot see whether the archive was copied elsewhere or still exists.
- Equal row counts prove that no row is missing. They do not prove that every value is right.
- Encryption hides an archive but does not prove who made it. Someone who controls the database server could forge one.
- Anything written after the last backup is lost. Point-in-time recovery needs binary logs, which these scripts ignore.
- Stored procedures and events are not dumped. The migrations up to V51 create none.
- The snapshot is exact for InnoDB tables only, the MariaDB default. The migrations choose no other engine.
