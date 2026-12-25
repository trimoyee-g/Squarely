#!/bin/bash
set -euo pipefail

create_db() {
  echo "Creating database and login '$1'"
  psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" -v name="$1" -v password="$2" <<-'EOSQL'
    CREATE ROLE :"name" LOGIN PASSWORD :'password';
    CREATE DATABASE :"name" OWNER :"name";
    REVOKE CONNECT ON DATABASE :"name" FROM PUBLIC;
EOSQL
}

create_db auth "$AUTH_DB_PASSWORD"
create_db expenses "$EXPENSES_DB_PASSWORD"
create_db notify "$NOTIFY_DB_PASSWORD"
