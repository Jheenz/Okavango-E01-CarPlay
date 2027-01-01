#!/system/bin/sh

SOURCE=${0%/*}
WORK=/data/local/tmp/okavango-goc
APP_GID=$(cat "$SOURCE/app.uid" 2>/dev/null)
PERSISTENT=$(cat "$SOURCE/persistent" 2>/dev/null)
case "$APP_GID" in
    ''|*[!0-9]*) exit 2 ;;
esac
[ "$APP_GID" -ge 10000 ] && [ "$APP_GID" -le 19999 ] || exit 2

case "$1" in
    start)
        [ -f "$SOURCE/gocsdk" ] || exit 2
        [ -f "$SOURCE/gocsdk.stock" ] || exit 2
        [ -f "$SOURCE/supervise_gocsdk.sh" ] || exit 2
        cmp "$SOURCE/gocsdk.stock" /system/bin/gocsdk >/dev/null 2>&1 || exit 3
        mkdir -p "$WORK" || exit 4
        rm -f "$WORK/restore"
        cp "$SOURCE/gocsdk" "$WORK/gocsdk" || exit 5
        cp "$SOURCE/supervise_gocsdk.sh" "$WORK/supervise_gocsdk.sh" || exit 5
        cp "$SOURCE/app.pid" "$WORK/app.pid" 2>/dev/null || true
        chown 0:$APP_GID "$WORK" "$WORK/gocsdk" "$WORK/supervise_gocsdk.sh" || exit 6
        chmod 770 "$WORK" || exit 6
        chmod 700 "$WORK/gocsdk" "$WORK/supervise_gocsdk.sh" || exit 6
        TEST_SECONDS=600
        [ "$PERSISTENT" = 1 ] && TEST_SECONDS=0
        GOC_WORK="$WORK" \
            GOC_CANDIDATE="$WORK/gocsdk" \
            GOC_SOCKET_GID="$APP_GID" \
            GOC_READY_SECONDS=180 \
            GOC_TEST_SECONDS="$TEST_SECONDS" \
            "$WORK/supervise_gocsdk.sh" detach
        ;;
    restore)
        [ -d "$WORK" ] || exit 0
        supervisor=
        if [ -r "$WORK/supervisor.pid" ]; then
            supervisor=$(cat "$WORK/supervisor.pid" 2>/dev/null)
        fi
        if [ -n "$supervisor" ] && kill -0 "$supervisor" 2>/dev/null; then
            echo release >"$WORK/restore" || exit 7
        elif [ -x "$WORK/supervise_gocsdk.sh" ]; then
            GOC_WORK="$WORK" \
                GOC_CANDIDATE="$WORK/gocsdk" \
                GOC_SOCKET_GID="$APP_GID" \
                "$WORK/supervise_gocsdk.sh" recover
        else
            start gocsdk
        fi
        ;;
    *)
        exit 64
        ;;
esac
