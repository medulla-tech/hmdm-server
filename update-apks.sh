#!/bin/bash
#
# SPDX-FileCopyrightText: 2026 Medulla / Natsu, http://www.medulla-tech.io
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Updates the APKs of an installed Headwind MDM from the hmdm-build package.

set -eu

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
APK_DIR="${1:-$SCRIPT_DIR/install/apk}"
PULSE_DIR="/var/lib/pulse2/clients/android"

if [ ! -d "$APK_DIR" ]; then
    echo "ERROR: APK directory not found: $APK_DIR"
    exit 1
fi

if ! command -v aapt > /dev/null; then
    echo "ERROR: aapt is required"
    exit 1
fi

# Tomcat context written by hmdm_install.sh: database access, files directory
# and public URL of the server
TOMCAT_HOME="${TOMCAT_HOME:-$(ls -d /var/lib/tomcat* 2>/dev/null | tail -n1)}"
CONTEXT_FILE="${CONTEXT_FILE:-$(grep -l 'name="files.directory"' "$TOMCAT_HOME"/conf/Catalina/*/*.xml 2>/dev/null | head -1 || true)}"
if [ -z "$CONTEXT_FILE" ] || [ ! -f "$CONTEXT_FILE" ]; then
    echo "ERROR: Headwind MDM context file not found: is Headwind MDM installed?"
    exit 1
fi

param() {
    grep -v '^[[:space:]]*<!--' "$CONTEXT_FILE" \
        | sed -nE "s|.*<Parameter name=\"$1\"[[:space:]]+value=\"([^\"]*)\".*|\1|p" \
        | head -1 \
        | sed -e 's/&quot;/"/g' -e "s/&apos;/'/g" -e 's/&lt;/</g' -e 's/&gt;/>/g' -e 's/&amp;/\&/g'
}

# Value for the MySQL option file: quoted, so that # or ; are not comments
cnf_value() {
    printf '"%s"' "$(printf '%s' "$1" | sed -e 's/\\/\\\\/g' -e 's/"/\\"/g')"
}

JDBC_URL="$(param JDBC.url)"
FILES_DIR="$(param files.directory)"
BASE_URL="$(param base.url)"
SQL_HOST="$(echo "$JDBC_URL" | sed -nE 's|^jdbc:[a-z]+://([^:/]+).*|\1|p')"
SQL_PORT="$(echo "$JDBC_URL" | sed -nE 's|^jdbc:[a-z]+://[^:/]+:([0-9]+)/.*|\1|p')"
SQL_BASE="$(echo "$JDBC_URL" | sed -nE 's|^jdbc:[a-z]+://[^/]+/([^?]+).*|\1|p')"

if [ -z "$SQL_HOST" ] || [ -z "$SQL_BASE" ] || [ -z "$FILES_DIR" ] || [ -z "$BASE_URL" ]; then
    echo "ERROR: could not read the database, files directory or base URL from $CONTEXT_FILE"
    exit 1
fi

# Credentials in a temporary file rather than on the command line
MYSQL_CNF="$(mktemp)"
trap 'rm -f "$MYSQL_CNF"' EXIT
chmod 600 "$MYSQL_CNF"
{
    echo "[client]"
    echo "host=$SQL_HOST"
    echo "port=${SQL_PORT:-3306}"
    echo "user=$(cnf_value "$(param JDBC.username)")"
    echo "password=$(cnf_value "$(param JDBC.password)")"
} > "$MYSQL_CNF"

sql() {
    mysql --defaults-extra-file="$MYSQL_CNF" -N -B "$SQL_BASE" -e "$1"
}

TOMCAT_USER="$(ls -ld "$TOMCAT_HOME/webapps" | awk '{print $3}')"

echo "Context : $CONTEXT_FILE"
echo "Files   : $FILES_DIR"
echo "URL     : $BASE_URL/files"
echo

UPDATED=0

for APK in "$APK_DIR"/*.apk; do
    [ -f "$APK" ] || continue
    NAME="$(basename "$APK")"

    BADGING="$(aapt dump badging "$APK" 2>/dev/null | head -1)"
    PKG="$(echo "$BADGING" | sed -nE "s/^package: name='([^']+)'.*/\1/p")"
    VERSION_CODE="$(echo "$BADGING" | sed -nE "s/.* versionCode='([0-9]+)'.*/\1/p")"
    VERSION="$(echo "$BADGING" | sed -nE "s/.* versionName='([^']*)'.*/\1/p")"

    # These values go into SQL: refuse anything unexpected
    if ! [[ "$PKG" =~ ^[A-Za-z0-9._]+$ ]] || ! [[ "$VERSION" =~ ^[A-Za-z0-9._-]+$ ]] || [ -z "$VERSION_CODE" ]; then
        echo "WARNING: $NAME skipped, cannot read its package or version"
        continue
    fi

    APP_IDS="$(sql "SELECT id FROM applications WHERE pkg = '$PKG' AND type = 'app'")"
    if [ -z "$APP_IDS" ]; then
        echo "$NAME ($PKG): not declared in Headwind MDM, skipped"
        continue
    fi

    # The file is served to the devices from the files directory
    if ! cmp -s "$APK" "$FILES_DIR/$NAME"; then
        cp "$APK" "$FILES_DIR/$NAME"
        chown "$TOMCAT_USER:$TOMCAT_USER" "$FILES_DIR/$NAME"
        chmod 644 "$FILES_DIR/$NAME"
    fi
    URL="$BASE_URL/files/$NAME"

    for APP_ID in $APP_IDS; do
        if [ -n "$(sql "SELECT id FROM applicationversions WHERE applicationId = $APP_ID AND version = '$VERSION'")" ]; then
            echo "$NAME ($PKG $VERSION): already up to date"
            continue
        fi

        # Never go back to an older version than the one in the database
        OLDER="$(sql "SELECT mdm_app_version_comparison_index('$VERSION') < MAX(mdm_app_version_comparison_index(version))
            FROM applicationversions WHERE applicationId = $APP_ID")"
        if [ "$OLDER" = "1" ]; then
            echo "$NAME ($PKG $VERSION): older than the current version, skipped"
            continue
        fi

        # Same latest version computation as the server (ApplicationMapper)
        NEW_ID="$(sql "
            START TRANSACTION;
            INSERT INTO applicationversions (applicationId, version, versionCode, url)
                VALUES ($APP_ID, '$VERSION', $VERSION_CODE, '$URL');
            SET @new_id = LAST_INSERT_ID();
            UPDATE applications SET latestVersion = (
                SELECT id FROM applicationversions apv1
                WHERE apv1.applicationId = applications.id
                AND mdm_app_version_comparison_index(apv1.version) =
                    (SELECT MAX(mdm_app_version_comparison_index(apv2.version))
                     FROM applicationversions apv2
                     WHERE apv2.applicationId = applications.id)
                LIMIT 1)
            WHERE id = $APP_ID;
            COMMIT;
            SELECT @new_id;")"

        LATEST_ID="$(sql "SELECT latestVersion FROM applications WHERE id = $APP_ID")"
        if [ "$LATEST_ID" != "$NEW_ID" ]; then
            echo "$NAME ($PKG $VERSION): added, but not the latest version: configurations left unchanged"
            continue
        fi

        # Point the configurations using this application to the new version
        sql "
            START TRANSACTION;
            UPDATE configurationapplications SET applicationVersionId = $NEW_ID
                WHERE applicationId = $APP_ID AND action <> 2;
            UPDATE configurations SET mainAppId = $NEW_ID
                WHERE mainAppId IN (SELECT id FROM applicationversions WHERE applicationId = $APP_ID);
            UPDATE configurations SET contentAppId = $NEW_ID
                WHERE contentAppId IN (SELECT id FROM applicationversions WHERE applicationId = $APP_ID);
            COMMIT;"

        echo "$NAME ($PKG $VERSION): installed and set in the configurations"
        UPDATED=$((UPDATED + 1))
    done

    # Medulla also distributes the launcher from its own clients folder
    if [ "$PKG" = "com.hmdm.launcher" ] && [ -d "$PULSE_DIR" ]; then
        cp "$APK" "$PULSE_DIR/$NAME"
        chmod 644 "$PULSE_DIR/$NAME"
        ln -sfn "$NAME" "$PULSE_DIR/hmdm-latest.apk"
    fi
done

echo
echo "$UPDATED application version(s) updated"
