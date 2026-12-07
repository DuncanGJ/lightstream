#!/bin/sh
# Self-check for lsctl. It needs no phone. Run: scripts/test-lsctl.sh
set -eu
here=$(dirname "$0")
xml=$(mktemp)
trap 'rm -f "$xml"' EXIT

"$here/lsctl" --help > /dev/null || { echo "FAIL: --help"; exit 1; }
for c in doctor install launch dump tap back media session wake swipe type network wait screenshot logs covers cleanup; do
    "$here/lsctl" "$c" --help | grep -q "^Usage: scripts/lsctl $c" || { echo "FAIL: $c --help"; exit 1; }
done

if err=$("$here/lsctl" nonsense 2>&1 > /dev/null); then
    echo "FAIL: accepted an unknown subcommand"; exit 1
fi
case "$err" in *"unknown subcommand 'nonsense'"*) ;; *) echo "FAIL: unknown subcommand message: $err"; exit 1 ;; esac

if err=$("$here/lsctl" swipe 1 2 x 4 2>&1 > /dev/null); then
    echo "FAIL: swipe accepted a coordinate that is not a number"; exit 1
fi
case "$err" in *"whole numbers"*) ;; *) echo "FAIL: swipe message: $err"; exit 1 ;; esac

if err=$("$here/lsctl" network sideways 2>&1 > /dev/null); then
    echo "FAIL: network accepted a state that is neither on nor off"; exit 1
fi
case "$err" in *"on or off"*) ;; *) echo "FAIL: network message: $err"; exit 1 ;; esac

if err=$("$here/lsctl" type "it's" 2>&1 > /dev/null); then
    echo "FAIL: type accepted a single quote"; exit 1
fi
case "$err" in *"single quote"*) ;; *) echo "FAIL: type message: $err"; exit 1 ;; esac

cat > "$xml" <<'EOF'
<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><hierarchy rotation="0"><node index="0" text="" resource-id="" class="android.widget.FrameLayout" package="x.y" content-desc="" clickable="false" bounds="[0,0][1080,1240]"><node index="0" text="Albums" resource-id="" class="android.widget.TextView" package="x.y" content-desc="" clickable="false" bounds="[40,200][400,280]" /><node index="1" text="" resource-id="" class="android.view.View" package="x.y" content-desc="Play &quot;Rock &amp; Roll&quot;" clickable="true" bounds="[900,1100][1040,1200]" /><node index="2" text="Line one&#10;C:\two" resource-id="" class="android.widget.TextView" package="x.y" content-desc="" clickable="false" bounds="[40,300][400,380]" /></node></hierarchy>
EOF
want='{"nodes":[{"text":"Albums","desc":"","bounds":[40,200,400,280]},{"text":"","desc":"Play \"Rock & Roll\"","bounds":[900,1100,1040,1200]},{"text":"Line one\nC:\\two","desc":"","bounds":[40,300,400,380]}]}'
got=$(LSCTL_DUMP_XML="$xml" "$here/lsctl" dump)
[ "$got" = "$want" ] || { echo "FAIL: dump parser"; echo "want $want"; echo "got  $got"; exit 1; }
cat > "$xml" <<'EOF'
    x.other/sess (userId=0)
      package=x.other
      state=PlaybackState {state=PAUSED(2), position=1, buffered position=0, speed=1.0}
      metadata: size=1, description=Wrong, Other, Session
    id io.github.duncangj.lightstream/id (userId=0)
      package=io.github.duncangj.lightstream
      active=true
      state=PlaybackState {state=PLAYING(3), position=51243, buffered position=65384, speed=1.0}
      metadata: size=7, description=Say "Hi", An Artist, An Album
EOF
want='{"state":"PLAYING","positionMs":51243,"description":"Say \"Hi\", An Artist, An Album"}'
got=$(LSCTL_SESSION_DUMP="$xml" "$here/lsctl" session)
[ "$got" = "$want" ] || { echo "FAIL: session parser"; echo "want $want"; echo "got  $got"; exit 1; }
printf 'al-1.png\nal-2.png\n' > "$xml"
want='{"covers":["al-1.png","al-2.png"]}'
got=$(LSCTL_COVERS_LIST="$xml" "$here/lsctl" covers)
[ "$got" = "$want" ] || { echo "FAIL: covers list"; echo "want $want"; echo "got  $got"; exit 1; }
echo ok
