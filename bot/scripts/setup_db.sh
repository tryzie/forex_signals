#!/usr/bin/env bash
# Creates the PostgreSQL user the bot logs in with, and writes its credentials into conf.xml.
# The bot creates the database itself on first start (the user gets CREATEDB for that).
#
#   sudo ./scripts/setup_db.sh                       # user "bot", random password, conf.xml next to this folder
#   sudo ./scripts/setup_db.sh bot 'MyPassw0rd' /opt/smt-bot/conf.xml
#
# The password is written to conf.xml as TYPE="PLAIN"; the bot encrypts it on its next start.
set -euo pipefail

DB_USER="${1:-bot}"
DB_PASS="${2:-$(head -c 32 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 24)}"
CONF="${3:-$(cd "$(dirname "$0")/.." && pwd)/conf.xml}"

if [[ ! "$DB_USER" =~ ^[a-z_][a-z0-9_]{0,62}$ ]]; then
  echo "User name may only contain lowercase letters, digits and _" >&2; exit 1
fi
if [[ ! "$DB_PASS" =~ ^[A-Za-z0-9._@%+=-]{12,}$ ]]; then
  echo "Use a password of at least 12 characters from A-Z a-z 0-9 . _ @ % + = -" >&2; exit 1
fi
if [[ ! -f "$CONF" ]]; then
  EXAMPLE="$(dirname "$CONF")/conf.example.xml"
  if [[ -f "$EXAMPLE" ]]; then
    cp "$EXAMPLE" "$CONF"
    echo "Created $CONF from conf.example.xml"
  else
    echo "conf.xml not found at $CONF" >&2; exit 1
  fi
fi

# Create the user, or reset its password if it already exists. LOGIN + CREATEDB only (not a superuser).
sudo -u postgres psql -v ON_ERROR_STOP=1 -q \
  -v u="$DB_USER" -v p="$DB_PASS" <<'SQL'
SELECT format('CREATE ROLE %I LOGIN CREATEDB PASSWORD %L', :'u', :'p')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'u') \gexec
SELECT format('ALTER ROLE %I LOGIN CREATEDB PASSWORD %L', :'u', :'p') \gexec
SQL

# Put the credentials into conf.xml (works whether the current values are PLAIN or ENCRYPTED).
cp "$CONF" "$CONF.bak"
sed -i -E \
  -e "s#<USERNAME TYPE=\"[A-Z]+\">[^<]*</USERNAME>#<USERNAME TYPE=\"PLAIN\">${DB_USER}</USERNAME>#" \
  -e "s#<PASSWORD TYPE=\"[A-Z]+\">[^<]*</PASSWORD>#<PASSWORD TYPE=\"PLAIN\">${DB_PASS}</PASSWORD>#" \
  "$CONF"

echo "PostgreSQL user '${DB_USER}' is ready (LOGIN, CREATEDB)."
echo "conf.xml updated: ${CONF}  (backup: ${CONF}.bak)"
echo "Start the bot: it creates the database and encrypts the password in conf.xml."
echo "Delete ${CONF}.bak after that, since it still has the password in plain text."
