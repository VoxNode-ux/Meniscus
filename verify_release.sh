#!/usr/bin/env bash
# =====================================================================================================
# Meniscus release verification (dev.meniscus.app)
#
#   1. tap     raw sendevent touch -> "frame captured" latency, single edge tap  (budget < 35 ms)
#              vs. a 3-finger swipe baseline (touch -> screenshot file on disk, informational ~150-250 ms)
#   2. gfx     dumpsys gfxinfo: 0 frames while idle, 0 janky frames while interacting,
#              at 120 Hz and 144 Hz, in 3D and 2D render modes
#   3. leak    50 foreground/background cycles; meminfo Graphics + native heap + SurfaceFlinger allocator
#              + dmabuf must return to baseline (no HardwareBuffer leak)
#   4. apk     apkanalyzer: fail on INTERNET / ACCESS_NETWORK_STATE, or on any non-allowlisted DEX namespace
#   (opt) unit ./gradlew :app:testDebugUnitTest  (FluidPhysicsTest, pure JVM)
#
# Exit code: 0 = every executed check passed, 1 = at least one FAIL, 2 = bad usage / no adb.
# SKIPs (missing device capability, no 144 Hz panel, ...) never hide silently; --strict turns them into FAIL.
#
# Preconditions for the device phases (the script verifies and reports each one):
#   * release (or debug) build installed, Meniscus accessibility service enabled, overlay permission granted
#   * the TARGET app (default com.android.settings) is whitelisted in Meniscus so the edge bezel attaches
#   * device unlocked, portrait, screen on.  Use --setup to auto-grant overlay + accessibility via adb.
#   * Switching 3D <-> 2D needs `run-as` (debuggable build); otherwise the script asks you to flip it in the app.
# =====================================================================================================
set -u -o pipefail

PKG="${PKG:-dev.meniscus.app}"
SVC="$PKG/$PKG.MeniscusService"
TARGET="${TARGET:-com.android.settings}"
APK="${APK:-app/build/outputs/apk/release/app-release.apk}"
MAPPING="${MAPPING:-app/build/outputs/mapping/release/mapping.txt}"
SERIAL="${ANDROID_SERIAL:-}"
TAPS="${TAPS:-30}"
CYCLES="${CYCLES:-50}"
HZ_LIST="${HZ_LIST:-120 144}"
IDLE_S="${IDLE_S:-6}"
TAP_BUDGET_MS="${TAP_BUDGET_MS:-35}"
SWIPE_LO_MS="${SWIPE_LO_MS:-150}"
SWIPE_HI_MS="${SWIPE_HI_MS:-250}"
LEAK_GFX_KB="${LEAK_GFX_KB:-2048}"        # allowed growth of meminfo "Graphics" (KB) between cycle 10 and cycle N
LEAK_NATIVE_KB="${LEAK_NATIVE_KB:-6144}"  # allowed growth of Native Heap (KB); one leaked 1080x2400 ARGB bitmap = 10 MB
LEAK_SF_KB="${LEAK_SF_KB:-2048}"          # allowed growth of SurfaceFlinger GraphicBufferAllocator total (KB)
APK_ALLOW_RE="${APK_ALLOW_RE:-}"; [ -n "$APK_ALLOW_RE" ] || APK_ALLOW_RE='^(dev\.meniscus\.app|kotlin(\..*)?)$'
REPORT="${REPORT:-verify_report.md}"
PHASES="tap gfx leak crash apk"
DO_SETUP=0; STRICT=0; DO_UNIT=0; CLEANUP=1

usage() {
  cat <<EOF
Usage: $0 [options]
  -s SERIAL        adb device serial            --apk FILE       release APK (default: $APK)
  --mapping FILE   R8 mapping.txt               --target PKG     foreground app for the tests ($TARGET)
  --only PHASES    e.g. "apk" or "tap gfx"      --setup          grant overlay + enable accessibility via adb
  --taps N         tap samples (default $TAPS)  --cycles N       app-switch cycles (default $CYCLES)
  --unit           also run ./gradlew :app:testDebugUnitTest
  --strict         SKIP counts as FAIL          --keep-shots     do not delete PNGs written during the run
EOF
}
while [ $# -gt 0 ]; do
  case "$1" in
    -s) SERIAL="$2"; shift 2;;
    --apk) APK="$2"; shift 2;;
    --mapping) MAPPING="$2"; shift 2;;
    --target) TARGET="$2"; shift 2;;
    --only) PHASES="$2"; shift 2;;
    --taps) TAPS="$2"; shift 2;;
    --cycles) CYCLES="$2"; shift 2;;
    --setup) DO_SETUP=1; shift;;
    --unit) DO_UNIT=1; shift;;
    --strict) STRICT=1; shift;;
    --keep-shots) CLEANUP=0; shift;;
    -h|--help) usage; exit 0;;
    *) echo "unknown option: $1"; usage; exit 2;;
  esac
done

# ----------------------------------------------------------------------------------------- reporting
NPASS=0; NFAIL=0; NWARN=0; NSKIP=0
if [ -t 1 ]; then G=$'\e[32m'; R=$'\e[31m'; Y=$'\e[33m'; B=$'\e[36m'; N=$'\e[0m'; else G=; R=; Y=; B=; N=; fi
RPT_ROWS=""
ok()   { NPASS=$((NPASS+1)); printf '%s[PASS]%s %s\n' "$G" "$N" "$*"; }
bad()  { NFAIL=$((NFAIL+1)); printf '%s[FAIL]%s %s\n' "$R" "$N" "$*"; }
warn() { NWARN=$((NWARN+1)); printf '%s[WARN]%s %s\n' "$Y" "$N" "$*"; }
skip() { NSKIP=$((NSKIP+1)); printf '%s[SKIP]%s %s\n' "$Y" "$N" "$*"; [ "$STRICT" = 1 ] && NFAIL=$((NFAIL+1)); return 0; }
hdr()  { printf '\n%s== %s ==%s\n' "$B" "$*" "$N"; }
row()  { RPT_ROWS="$RPT_ROWS$*"$'\n'; }
want() { case " $PHASES " in *" $1 "*) return 0;; esac; return 1; }

# ----------------------------------------------------------------------------------------- adb helpers
ADB=(adb); [ -n "$SERIAL" ] && ADB=(adb -s "$SERIAL")
sh_()  { "${ADB[@]}" shell "$@" 2>/dev/null | tr -d '\r'; }
shq()  { "${ADB[@]}" shell "$1" 2>/dev/null | tr -d '\r'; }        # one string, evaluated by the device shell
SU=""                                                               # becomes "su -c" if raw input needs root

stats() {   # stdin: numbers, one per line -> "n min median p95 max"
  sort -n | awk '{a[NR]=$1} END{ if(NR==0){print "0 0 0 0 0"; exit}
    m=a[int((NR+1)/2)]; p=a[int(NR*0.95+0.999)>NR?NR:int(NR*0.95+0.999)];
    printf "%d %.1f %.1f %.1f %.1f\n", NR, a[1], m, p, a[NR] }'
}

num() { sed -n "s/.*$1[^0-9]*\([0-9][0-9]*\).*/\1/p" | head -1; }

# ----------------------------------------------------------------------------------------- phase 4: APK
find_apkanalyzer() {
  command -v apkanalyzer 2>/dev/null && return
  local r
  for r in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "$HOME/Android/Sdk" "$HOME/Library/Android/sdk"; do
    [ -n "$r" ] || continue
    for c in "$r"/cmdline-tools/*/bin/apkanalyzer "$r"/tools/bin/apkanalyzer; do [ -x "$c" ] && { echo "$c"; return; }; done
  done
}

phase_apk() {
  hdr "4/4  APK audit (apkanalyzer): no INTERNET, no third-party DEX namespaces"
  local AA; AA="$(find_apkanalyzer)"
  if [ -z "$AA" ]; then bad "apkanalyzer not found (install Android cmdline-tools, set ANDROID_HOME)"; return; fi
  if [ ! -f "$APK" ]; then bad "APK not found: $APK  (build: ./gradlew :app:assembleRelease, or pass --apk)"; return; fi
  echo "apkanalyzer: $AA"; echo "apk:         $APK"

  local perms; perms="$("$AA" manifest permissions "$APK" 2>&1)"
  if [ $? -ne 0 ] && ! printf '%s' "$perms" | grep -q 'android.permission'; then
    # an APK with zero permissions prints nothing and exits 0; a non-zero exit with no permissions is a tool error
    [ -n "$perms" ] && { bad "apkanalyzer manifest permissions failed: $perms"; return; }
  fi
  echo "declared permissions:"; printf '%s\n' "${perms:-  (none)}" | sed 's/^/  /'
  local net; net="$(printf '%s\n' "$perms" | grep -E 'android\.permission\.(INTERNET|ACCESS_NETWORK_STATE|ACCESS_WIFI_STATE|CHANGE_NETWORK_STATE|CHANGE_WIFI_STATE)' || true)"
  local merged; merged="$("$AA" manifest print "$APK" 2>/dev/null | grep -E 'android\.permission\.(INTERNET|ACCESS_NETWORK_STATE)' || true)"
  if [ -n "$net$merged" ]; then bad "network permission present: $(printf '%s %s' "$net" "$merged" | tr '\n' ' ')"; else ok "no INTERNET / ACCESS_NETWORK_STATE in the merged manifest"; fi
  local extra; extra="$(printf '%s\n' "$perms" | grep -vE 'SYSTEM_ALERT_WINDOW|QUERY_ALL_PACKAGES|^$' || true)"
  [ -n "$extra" ] && warn "unexpected permissions: $(printf '%s' "$extra" | tr '\n' ' ')"

  local mflag=(); [ -f "$MAPPING" ] && mflag=(--proguard-mappings "$MAPPING")
  [ -f "$MAPPING" ] && echo "mapping:     $MAPPING (names de-obfuscated)" || warn "no mapping.txt: R8-renamed classes cannot be attributed to a library"
  local pk; pk="$("$AA" dex packages --defined-only ${mflag[@]+"${mflag[@]}"} "$APK" 2>&1)"
  if [ $? -ne 0 ]; then bad "apkanalyzer dex packages failed: $(printf '%s' "$pk" | head -3)"; return; fi
  local names foreign rootcnt
  names="$(printf '%s\n' "$pk" | awk '$1=="P"{print $NF}' | sort -u)"
  if [ -z "$names" ]; then bad "could not parse any package rows from 'apkanalyzer dex packages' (format changed?)"; return; fi
  printf '%s\n' "$names" | grep -qx 'dev.meniscus.app' || warn "dev.meniscus.app namespace not listed (fully renamed without mapping?)"
  echo "DEX namespaces:"; printf '%s\n' "$names" | sed 's/^/  /'
  rootcnt="$(printf '%s\n' "$names" | grep -cE '^(<default>|)$' || true)"
  # Newer apkanalyzer also prints a <TOTAL> row and the parent packages of dev.meniscus.app (dev, dev.meniscus);
  # those are rows for our own package tree, not libraries, so they are not "foreign".
  foreign="$(printf '%s\n' "$names" | grep -vE '^(<default>|<TOTAL>|dev|dev\.meniscus|)$' | grep -vE "$APK_ALLOW_RE" || true)"
  if [ -n "$foreign" ]; then bad "third-party DEX namespaces: $(printf '%s' "$foreign" | tr '\n' ' ')"
  else ok "every DEX namespace is dev.meniscus.app or the Kotlin stdlib"; fi
  if [ "$rootcnt" -gt 0 ] && [ ! -f "$MAPPING" ]; then warn "root-package (renamed) classes exist and no mapping.txt was supplied; they were not attributed"; fi

  local files; files="$("$AA" files list "$APK" 2>/dev/null)"
  local so ver; so="$(printf '%s\n' "$files" | grep -E '^/lib/.*\.so$' || true)"
  ver="$(printf '%s\n' "$files" | grep -E '^/META-INF/.*\.version$' || true)"
  if [ -n "$so" ]; then bad "native libraries bundled: $(printf '%s' "$so" | tr '\n' ' ')"; else ok "no bundled native libraries"; fi
  if [ -n "$ver" ]; then bad "library version markers (third-party deps) in META-INF: $(printf '%s' "$ver" | tr '\n' ' ')"; else ok "no library .version markers in META-INF"; fi
  local dbg tsdk msdk appid
  dbg="$("$AA" manifest debuggable "$APK" 2>/dev/null)"; tsdk="$("$AA" manifest target-sdk "$APK" 2>/dev/null)"
  msdk="$("$AA" manifest min-sdk "$APK" 2>/dev/null)"; appid="$("$AA" manifest application-id "$APK" 2>/dev/null)"
  [ "$dbg" = "false" ] && ok "release is not debuggable" || bad "APK debuggable=$dbg (must be false)"
  [ "$tsdk" = "${EXPECT_TARGET_SDK:-37}" ] && ok "targetSdk $tsdk" || bad "targetSdk $tsdk != ${EXPECT_TARGET_SDK:-37}"
  [ "$msdk" = "${EXPECT_MIN_SDK:-30}" ] && ok "minSdk $msdk" || bad "minSdk $msdk != ${EXPECT_MIN_SDK:-30}"
  [ "$appid" = "$PKG" ] && ok "applicationId $appid" || bad "applicationId '$appid' != $PKG"
  local AS; AS="$(command -v apksigner || ls "${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/nonexistent}}"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -1)"
  if [ -n "$AS" ]; then
    local sig; sig="$("$AS" verify --verbose --print-certs "$APK" 2>&1)"
    if printf '%s' "$sig" | grep -q 'Verifies'; then
      ok "APK signature verifies"
      printf '%s' "$sig" | grep -q 'Verified using v2 scheme (APK Signature Scheme v2): true\|Verified using v3 scheme.*: true' && ok "v2/v3 signature scheme present" || warn "no v2/v3 signature"
      printf '%s' "$sig" | grep -qi 'CN=Android Debug' && warn "signed with the DEBUG key (fine for CI, not for a store release)"
    else bad "apksigner verify failed: $(printf '%s' "$sig" | head -2 | tr '\n' ' ')"; fi
  else warn "apksigner not found: signature not checked"; fi
  local sz; sz="$(stat -c %s "$APK" 2>/dev/null || stat -f %z "$APK")"
  row "| APK size | $((sz/1024)) KB |"
  row "| Permissions | $(printf '%s' "${perms:-none}" | sed 's/android.permission.//' | tr '\n' ',' | sed 's/,$//') |"
  row "| DEX namespaces | $(printf '%s' "$names" | tr '\n' ',' | sed 's/,$//') |"
}

# ----------------------------------------------------------------------------------------- device bootstrap
DISP_W=0; DISP_H=0; DENS=420; TDEV=""; MAXX=0; MAXY=0; HAVE_DEV=0

device_init() {
  command -v adb >/dev/null || { echo "adb not found"; exit 2; }
  local st; st="$("${ADB[@]}" get-state 2>/dev/null | tr -d '\r')"
  [ "$st" = "device" ] || { bad "no adb device in state 'device' (got '${st:-none}')"; return 1; }
  local sdk; sdk="$(sh_ getprop ro.build.version.sdk)"
  echo "device: $(sh_ getprop ro.product.model)  sdk=$sdk  abi=$(sh_ getprop ro.product.cpu.abi)"
  [ "${sdk:-0}" -ge 30 ] 2>/dev/null || warn "sdk $sdk < 30 (minSdk of Meniscus)"
  if [ -z "$(sh_ pm path "$PKG")" ]; then bad "$PKG is not installed (adb install -r app-release.apk)"; return 1; fi

  if [ "$DO_SETUP" = 1 ]; then
    sh_ appops set "$PKG" SYSTEM_ALERT_WINDOW allow
    local cur; cur="$(sh_ settings get secure enabled_accessibility_services)"
    case "$cur" in *"$SVC"*) :;; null|"") sh_ settings put secure enabled_accessibility_services "$SVC";; *) sh_ settings put secure enabled_accessibility_services "$cur:$SVC";; esac
    sh_ settings put secure accessibility_enabled 1
    echo "setup: overlay permission + accessibility service enabled"
  fi
  case "$(sh_ appops get "$PKG" SYSTEM_ALERT_WINDOW)" in *allow*) ok "overlay (SYSTEM_ALERT_WINDOW) granted";; *) bad "overlay permission missing (use --setup)"; return 1;; esac
  case "$(sh_ settings get secure enabled_accessibility_services)" in *"$PKG"*) ok "accessibility service enabled";; *) bad "accessibility service not enabled (use --setup)"; return 1;; esac

  local sz; sz="$(sh_ wm size | tail -1 | grep -oE '[0-9]+x[0-9]+')"
  DISP_W="${sz%x*}"; DISP_H="${sz#*x}"
  DENS="$(sh_ wm density | tail -1 | grep -oE '[0-9]+$')"; DENS="${DENS:-420}"
  [ "$DISP_W" -lt "$DISP_H" ] 2>/dev/null || { bad "display $DISP_W x $DISP_H is not portrait; rotate the device"; return 1; }
  echo "display: ${DISP_W}x${DISP_H} @ ${DENS}dpi"
  return 0
}

discover_touch() {
  local line
  line="$(sh_ getevent -pl | awk '
    function flush() { if (dev != "" && mx != "" && my != "") printf "%s %s %s %s\n", dev, mx, my, direct }
    /^add device/ { flush(); dev=$NF; mx=""; my=""; direct=0; next }
    /ABS_MT_POSITION_X/ { if (match($0,/max [0-9]+/)) mx=substr($0,RSTART+4,RLENGTH-4) }
    /ABS_MT_POSITION_Y/ { if (match($0,/max [0-9]+/)) my=substr($0,RSTART+4,RLENGTH-4) }
    /INPUT_PROP_DIRECT/ { direct=1 }
    END { flush() }' | sort -k4,4nr | head -1)"
  [ -n "$line" ] || return 1
  set -- $line; TDEV="$1"; MAXX="$2"; MAXY="$3"
  if [ "$(sh_ "[ -w $TDEV ] && echo y")" != "y" ]; then
    if [ "$(sh_ "su -c 'echo y'" 2>/dev/null)" = "y" ]; then SU="su -c"; else
      skip "cannot write $TDEV as shell and no su: raw sendevent injection impossible on this device"; return 1; fi
  fi
  echo "touchscreen: $TDEV  range 0..$MAXX x 0..$MAXY  ${SU:+(via su)}"
  HAVE_DEV=1; return 0
}

dev_run() { if [ -n "$SU" ]; then shq "su -c '$1'"; else shq "$1"; fi; }

home() { sh_ input keyevent KEYCODE_HOME; }
launch() { sh_ monkey -p "$1" -c android.intent.category.LAUNCHER 1 >/dev/null; }
service_pid() { sh_ pidof "$PKG" | awk '{print $1}'; }

# bezel geometry: ask WindowManager, fall back to the layout constants in MeniscusService (38 x 96 dp, top-right, y=0.38H)
BZ_X=0; BZ_Y=0
bezel_center() {
  local w f nums
  w="$(sh_ dumpsys window windows)"
  f="$(printf '%s\n' "$w" | awk '/Window #[0-9]+ Window\{.*MeniscusBezel/{s=1} s && /(frame|mFrame)=\[/ {print; exit}' \
        | grep -oE '(^| )(mFrame|frame)=\[-?[0-9]+,-?[0-9]+\]\[-?[0-9]+,-?[0-9]+\]' | head -1 | grep -oE '\[.*')"
  if [ -n "$f" ]; then
    nums=( $(printf '%s' "$f" | tr -c '0-9-' ' ') )                      # l t r b
    BZ_X=$(( (nums[0] + nums[2]) / 2 )); BZ_Y=$(( (nums[1] + nums[3]) / 2 )); return 0
  fi
  printf '%s\n' "$w" | grep -q 'MeniscusBezel' || return 1
  BZ_X=$(( DISP_W - 38 * DENS / 160 / 2 )); BZ_Y=$(( DISP_H * 38 / 100 + 96 * DENS / 160 / 2 )); return 0
}

# ----------------------------------------------------------------------------------------- render mode switching
HAVE_RUNAS=0
set_mode() {   # 2=3D 1=2D 0=OFF  (Prefs: file meniscus_prefs.xml, key "render_mode")
  local m="$1" name; case "$m" in 2) name=3D;; 1) name=2D;; *) name=OFF;; esac
  if [ "$HAVE_RUNAS" = 1 ]; then
    local tmp; tmp="$(mktemp)"
    cat > "$tmp" <<EOF
f=shared_prefs/meniscus_prefs.xml
[ -f \$f ] || printf "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n</map>\n" > \$f
if grep -q 'name="render_mode"' \$f; then sed -i 's|<int name="render_mode" value="[0-9]*" />|<int name="render_mode" value="$m" />|' \$f
else sed -i 's|</map>|    <int name="render_mode" value="$m" />\n</map>|' \$f; fi
if grep -q 'name="allowed_apps"' \$f; then grep -q '>$TARGET<' \$f || sed -i 's|<set name="allowed_apps">|<set name="allowed_apps"><string>$TARGET</string>|' \$f
else sed -i 's|</map>|    <set name="allowed_apps"><string>$TARGET</string></set>\n</map>|' \$f; fi
EOF
    "${ADB[@]}" push "$tmp" /data/local/tmp/meniscus_mode.sh >/dev/null 2>&1; rm -f "$tmp"
    sh_ am force-stop "$PKG"; sleep 0.5
    sh_ run-as "$PKG" sh /data/local/tmp/meniscus_mode.sh
    sh_ settings put secure enabled_accessibility_services ""; sleep 0.7
    sh_ settings put secure enabled_accessibility_services "$SVC"; sh_ settings put secure accessibility_enabled 1
    sleep 2; return 0
  fi
  if [ -t 0 ]; then
    read -r -p "  >> set Meniscus render mode to $name in the app (release build: no run-as), then press Enter: " _
    return 0
  fi
  return 1
}

# ----------------------------------------------------------------------------------------- phase 1: tap latency
inject_tap() {   # x y  -> prints T0 (epoch ns, taken immediately before the SYN that completes DOWN)
  local tx ty; tx=$(( $1 * MAXX / DISP_W )); ty=$(( $2 * MAXY / DISP_H ))
  TRK=$(( ${TRK:-0} + 1 ))
  dev_run "D=$TDEV; sendevent \$D 3 57 $TRK; sendevent \$D 3 53 $tx; sendevent \$D 3 54 $ty; sendevent \$D 1 330 1; T=\$(date +%s%N); sendevent \$D 0 0 0; echo T0=\$T; sleep 0.03; sendevent \$D 3 57 -1; sendevent \$D 1 330 0; sendevent \$D 0 0 0" \
    | sed -n 's/^T0=//p'
}

inject_three_finger_swipe() {   # swipes 3 fingers downward through the middle of the screen; prints T0 (epoch ns) at first contact
  local D="$TDEV" x1 x2 x3 y0 y1 s ys c=""
  x1=$(( DISP_W * 25 / 100 * MAXX / DISP_W )); x2=$(( DISP_W * 50 / 100 * MAXX / DISP_W )); x3=$(( DISP_W * 75 / 100 * MAXX / DISP_W ))
  y0=$(( DISP_H * 35 / 100 * MAXY / DISP_H )); y1=$(( DISP_H * 65 / 100 * MAXY / DISP_H ))
  c="T=\$(date +%s%N); "
  local i=0 xs=($x1 $x2 $x3)
  for s in 0 1 2; do c="$c sendevent $D 3 47 $s; sendevent $D 3 57 $((900+s)); sendevent $D 3 53 ${xs[$s]}; sendevent $D 3 54 $y0;"; done
  c="$c sendevent $D 1 330 1; sendevent $D 0 0 0; echo T0=\$T;"
  for i in 1 2 3 4; do
    ys=$(( y0 + (y1 - y0) * i / 4 ))
    for s in 0 1 2; do c="$c sendevent $D 3 47 $s; sendevent $D 3 54 $ys;"; done
    c="$c sendevent $D 0 0 0;"
  done
  for s in 0 1 2; do c="$c sendevent $D 3 47 $s; sendevent $D 3 57 -1;"; done
  c="$c sendevent $D 1 330 0; sendevent $D 0 0 0"
  dev_run "$c" | sed -n 's/^T0=//p'
}

MARK_DIR=/data/local/tmp
phase_tap() {
  hdr "1/4  Single-tap edge capture vs 3-finger swipe (raw sendevent)"
  [ "$HAVE_DEV" = 1 ] || { skip "no raw touch device"; return; }
  home; sleep 0.6; launch "$TARGET"; sleep 2
  if ! bezel_center; then bad "MeniscusBezel window not found over $TARGET: whitelist it in Meniscus (or pass --target)"; return; fi
  echo "bezel centre: ($BZ_X,$BZ_Y) px"
  sh_ setprop log.tag.MeniscusTelemetry DEBUG
  sh_ touch $MARK_DIR/meniscus_mark
  local lat="" i t0 t1 line
  for i in $(seq 1 "$TAPS"); do
    sh_ logcat -c
    t0="$(inject_tap "$BZ_X" "$BZ_Y")"
    sleep 0.7
    line="$(sh_ logcat -d -v epoch -s MeniscusTelemetry:D | grep -m1 'capture_ns=' | awk '{print $1}')"
    if [ -n "$t0" ] && [ -n "$line" ]; then
      lat="$lat$(awk -v a="$line" -v b="$t0" 'BEGIN{printf "%.1f\n", a*1000 - b/1e6}')"$'\n'
    fi
    sleep 1.0                                  # let the 300 ms double-tap window close; one tap = one capture
  done
  local n min med p95 max
  read -r n min med p95 max < <(printf '%s' "$lat" | sed '/^$/d' | stats)
  echo "tap -> frame captured over $n/$TAPS taps (ms): min $min  median $med  p95 $p95  max $max"
  if [ "$n" -lt $((TAPS * 8 / 10)) ]; then
    bad "only $n/$TAPS taps produced a capture log line (bezel hit? screenshot throttled by the system: min ~1 s apart?)"
  elif awk -v p="$p95" -v b="$TAP_BUDGET_MS" 'BEGIN{exit !(p < b)}'; then
    ok "single-tap capture p95 ${p95} ms < ${TAP_BUDGET_MS} ms"
  else
    bad "single-tap capture p95 ${p95} ms >= ${TAP_BUDGET_MS} ms"
  fi
  row "| Single edge tap -> frame captured | $n | $min | $med | $p95 | $max | < $TAP_BUDGET_MS |"

  # ---- 3-finger swipe baseline: first contact -> PNG on disk (vendor gesture, informational)
  local sw="" j f
  for j in 1 2 3 4 5; do
    sh_ touch $MARK_DIR/meniscus_mark
    t0="$(inject_three_finger_swipe)"
    t1=""
    for _ in $(seq 1 60); do
      f="$(shq "find /sdcard/Pictures/Screenshots /sdcard/DCIM/Screenshots /sdcard/Pictures/Screenshot -maxdepth 1 -type f -newer $MARK_DIR/meniscus_mark 2>/dev/null | head -1")"
      if [ -n "$f" ]; then t1="$(shq 'date +%s%N')"; break; fi
      sleep 0.03
    done
    [ -n "$t0" ] && [ -n "$t1" ] && sw="$sw$(awk -v a="$t0" -v b="$t1" 'BEGIN{printf "%.1f\n",(b-a)/1e6}')"$'\n'
    sleep 1.5
  done
  read -r n min med p95 max < <(printf '%s' "$sw" | sed '/^$/d' | stats)
  if [ "$n" -eq 0 ]; then
    skip "3-finger swipe produced no screenshot file: gesture not supported/enabled on this ROM (Pixel has none)"
    row "| 3-finger swipe -> PNG on disk | 0 | - | - | - | - | $SWIPE_LO_MS-$SWIPE_HI_MS (info) |"
  else
    echo "3-finger swipe -> PNG saved over $n/5 (ms): min $min  median $med  max $max  (includes the ~swipe itself and PNG encode)"
    if awk -v m="$med" -v lo="$SWIPE_LO_MS" -v hi="$SWIPE_HI_MS" 'BEGIN{exit !(m>=lo && m<=hi)}'; then ok "3-finger baseline median ${med} ms inside the expected ${SWIPE_LO_MS}-${SWIPE_HI_MS} ms band"
    else warn "3-finger baseline median ${med} ms outside ${SWIPE_LO_MS}-${SWIPE_HI_MS} ms (vendor/sendevent-spawn dependent; informational)"; fi
    row "| 3-finger swipe -> PNG on disk | $n | $min | $med | $p95 | $max | $SWIPE_LO_MS-$SWIPE_HI_MS (info) |"
  fi
  sh_ setprop log.tag.MeniscusTelemetry ""
  if [ "$CLEANUP" = 1 ]; then
    shq "find /sdcard/Pictures/Meniscus /sdcard/Pictures/Screenshots /sdcard/DCIM/Screenshots -maxdepth 1 -type f -newer $MARK_DIR/meniscus_mark -delete 2>/dev/null; true" >/dev/null
  fi
  home
}

# ----------------------------------------------------------------------------------------- phase 2: gfxinfo
set_hz() {
  sh_ settings put system min_refresh_rate "$1"; sh_ settings put system peak_refresh_rate "$1"
  sh_ settings put system user_refresh_rate "$1" 2>/dev/null; sleep 2
}
hz_once() {   # one sample: SurfaceFlinger refresh-rate, else display mActiveMode fps
  local v
  v="$(sh_ dumpsys SurfaceFlinger | grep -m1 -iE 'refresh-rate *:' | grep -oE '[0-9]+(\.[0-9]+)?' | head -1)"
  d="$(sh_ dumpsys display | grep -m1 -oE 'mActiveMode=Mode\{[^}]*fps=[0-9.]+' | grep -oE '[0-9.]+$')"
  printf '%s\n%s\n' "${v:-0}" "${d:-0}"
}
get_hz() {   # LTPO panels idle at 60 Hz: wake them with motion, sample for ~1.2 s, report the highest rate seen
  local best=0 i x
  sh_ input keyevent KEYCODE_WAKEUP
  for i in 1 2 3 4 5 6; do
    sh_ input swipe $((DISP_W / 2)) $((DISP_H * 6 / 10)) $((DISP_W / 2)) $((DISP_H * 4 / 10)) 150 &
    sleep 0.2
    for x in $(hz_once); do best="$(awk -v a="$best" -v b="$x" 'BEGIN{print (b>a)?b:a}')"; done
    wait
  done
  printf '%.0f' "$best"
}

gfx_read() {   # prints: total janky
  local d; d="$(sh_ dumpsys gfxinfo "$PKG")"
  local total janky
  total="$(printf '%s\n' "$d" | grep -m1 'Total frames rendered' | num 'Total frames rendered')"
  janky="$(printf '%s\n' "$d" | grep -m1 'Janky frames:' | num 'Janky frames:')"
  echo "${total:-0} ${janky:-0}"
}

phase_gfx() {
  hdr "2/4  Frame pacing (dumpsys gfxinfo): 0 idle frames, 0 janky frames @ 120/144 Hz, 3D + 2D"
  [ "$HAVE_DEV" = 1 ] || { skip "no raw touch device"; return; }
  local saved_min saved_peak hz mode name act
  saved_min="$(sh_ settings get system min_refresh_rate)"; saved_peak="$(sh_ settings get system peak_refresh_rate)"
  for hz in $HZ_LIST; do
    set_hz "$hz"; act="$(get_hz)"
    if [ "$act" != "$hz" ]; then skip "panel does not run at ${hz} Hz (SurfaceFlinger reports ${act} Hz)"; continue; fi
    for mode in 2 1; do
      name=3D; [ "$mode" = 1 ] && name=2D
      if ! set_mode "$mode"; then skip "cannot switch to $name (release build, non-interactive); rerun interactively or use a debuggable build"; continue; fi
      home; sleep 0.5; launch "$TARGET"; sleep 2.5
      if ! bezel_center; then bad "[$hz Hz/$name] bezel not attached over $TARGET"; continue; fi
      local tot jk
      sh_ dumpsys gfxinfo "$PKG" reset >/dev/null; sleep "$IDLE_S"
      read -r tot jk < <(gfx_read)
      if [ "$tot" -eq 0 ]; then ok "[$hz Hz/$name] idle for ${IDLE_S}s: 0 frames rendered"; else bad "[$hz Hz/$name] idle for ${IDLE_S}s rendered $tot frames (must be 0)"; fi
      local idle_tot="$tot"
      sh_ dumpsys gfxinfo "$PKG" reset >/dev/null
      local k; for k in 1 2 3 4 5 6 7 8; do inject_tap "$BZ_X" "$BZ_Y" >/dev/null; sleep 0.9; done
      sleep 0.5
      read -r tot jk < <(gfx_read)
      if [ "$tot" -eq 0 ]; then warn "[$hz Hz/$name] interaction drew 0 frames (taps missed the bezel?)"
      elif [ "$jk" -eq 0 ]; then ok "[$hz Hz/$name] $tot frames during 8 taps, 0 janky"
      else bad "[$hz Hz/$name] $jk janky of $tot frames"; fi
      row "| $hz Hz | $name | $idle_tot | $tot | $jk |"
      shq "find /sdcard/Pictures/Meniscus -maxdepth 1 -type f -newer $MARK_DIR/meniscus_mark -delete 2>/dev/null; true" >/dev/null
    done
  done
  sh_ settings put system min_refresh_rate "${saved_min/null/0}"; sh_ settings put system peak_refresh_rate "${saved_peak/null/0}"
  home
}

# ----------------------------------------------------------------------------------------- phase 3: leaks
mem_snapshot() {   # prints: graphics_kb native_kb sf_kb dmabuf_kb
  local pid m gfx nat sf dmb
  pid="$(service_pid)"; [ -n "$pid" ] || { echo "0 0 0 0"; return; }
  sh_ am send-trim-memory "$PKG" RUNNING_CRITICAL >/dev/null; sleep 1.2          # forces onTrimMemory + GC
  m="$(sh_ dumpsys meminfo "$PKG")"
  gfx="$(printf '%s\n' "$m" | grep -m1 -E '^ *Graphics:' | awk '{print $2}')"
  nat="$(printf '%s\n' "$m" | grep -m1 -E '^ *Native Heap:' | awk '{print $3}')"
  sf="$(sh_ dumpsys SurfaceFlinger | grep -m1 -iE 'Total allocated.*(estimate|by GraphicBufferAllocator)' | grep -oE '[0-9]+(\.[0-9]+)? KB' | head -1 | awk '{printf "%d", $1}')"
  dmb=0
  if [ -n "$(sh_ "command -v dmabuf_dump")" ]; then
    dmb="$(sh_ dmabuf_dump "$pid" 2>/dev/null | grep -iE 'PROCESS TOTAL|total' | grep -oE '[0-9]+ kB' | head -1 | awk '{print $1}')"
  fi
  echo "${gfx:-0} ${nat:-0} ${sf:-0} ${dmb:-0}"
}

phase_leak() {
  hdr "3/4  HardwareBuffer leak audit over $CYCLES app-switch cycles"
  [ "$HAVE_DEV" = 1 ] || { skip "no raw touch device"; return; }
  home; sleep 0.5; launch "$TARGET"; sleep 2
  if ! bezel_center; then bad "bezel not attached over $TARGET"; return; fi
  local c base_g base_n base_s base_d g n s d
  for c in $(seq 1 "$CYCLES"); do
    home; sleep 0.35; launch "$TARGET"; sleep 0.9
    bezel_center >/dev/null || true
    inject_tap "$BZ_X" "$BZ_Y" >/dev/null                                           # capture: wrap HardwareBuffer, copy, close
    sleep 0.9
    if [ "$c" = 10 ]; then read -r base_g base_n base_s base_d < <(mem_snapshot); echo "baseline @cycle 10: Graphics ${base_g} KB, Native ${base_n} KB, SF ${base_s} KB, dmabuf ${base_d} KB"; fi
    [ $((c % 10)) = 0 ] && [ "$c" != 10 ] && echo "  cycle $c ..."
  done
  if [ -z "${base_g:-}" ]; then skip "CYCLES < 10: no baseline taken"; home; return; fi
  read -r g n s d < <(mem_snapshot)
  echo "final    @cycle $CYCLES: Graphics ${g} KB, Native ${n} KB, SF ${s} KB, dmabuf ${d} KB"
  local dg=$((g - base_g)) dn=$((n - base_n)) ds=$((s - base_s)) dd=$((d - base_d))
  [ -n "$(service_pid)" ] || { bad "service process died during the cycles"; return; }
  [ "$dg" -le "$LEAK_GFX_KB" ] && ok "meminfo Graphics growth ${dg} KB <= ${LEAK_GFX_KB} KB" || bad "meminfo Graphics grew ${dg} KB (> ${LEAK_GFX_KB} KB): HardwareBuffer leak"
  [ "$dn" -le "$LEAK_NATIVE_KB" ] && ok "native heap growth ${dn} KB <= ${LEAK_NATIVE_KB} KB" || bad "native heap grew ${dn} KB (> ${LEAK_NATIVE_KB} KB): un-recycled screenshot bitmaps"
  if [ "$base_s" -gt 0 ]; then
    [ "$ds" -le "$LEAK_SF_KB" ] && ok "SurfaceFlinger allocator growth ${ds} KB <= ${LEAK_SF_KB} KB" || bad "SurfaceFlinger GraphicBufferAllocator grew ${ds} KB (> ${LEAK_SF_KB} KB)"
  else skip "SurfaceFlinger dump has no allocator total on this build"; fi
  if [ "$base_d" -gt 0 ]; then
    [ "$dd" -le 1024 ] && ok "dmabuf growth ${dd} kB <= 1024 kB" || bad "dmabuf mappings grew ${dd} kB"
  else skip "dmabuf_dump unavailable (needs Android 12+)"; fi
  row "| Graphics (meminfo) | $base_g | $g | $dg |"
  row "| Native heap | $base_n | $n | $dn |"
  row "| SurfaceFlinger allocator | $base_s | $s | $ds |"
  row "| dmabuf | $base_d | $d | $dd |"
  if [ "$CLEANUP" = 1 ]; then shq "find /sdcard/Pictures/Meniscus -maxdepth 1 -type f -newer $MARK_DIR/meniscus_mark -delete 2>/dev/null; true" >/dev/null; fi
  home
}

# ----------------------------------------------------------------------------------------- phase: crash / ANR stress
phase_crash() {
  hdr "crash  monkey stress: no crash, no ANR, process survives"
  [ "$HAVE_DEV" = 1 ] || { skip "no device bootstrap"; return; }
  sh_ logcat -c
  local out; out="$(sh_ monkey -p "$PKG" --throttle 40 --pct-syskeys 0 --pct-appswitch 5 -s "${MONKEY_SEED:-42}" -v "${MONKEY_EVENTS:-1500}" 2>&1)"
  if printf '%s' "$out" | grep -qE '// CRASH|// NOT RESPONDING|ANR'; then bad "monkey hit a crash/ANR: $(printf '%s' "$out" | grep -E '// CRASH|// NOT RESPONDING' | head -2 | tr '\n' ' ')"
  else ok "monkey ${MONKEY_EVENTS:-1500} events on $PKG: no crash/ANR"; fi
  local fatal; fatal="$(sh_ logcat -d -b crash 2>/dev/null | grep -c "$PKG")"
  [ "${fatal:-0}" -eq 0 ] && ok "crash log buffer clean for $PKG" || bad "crash buffer has $fatal entries mentioning $PKG"
  sh_ am force-stop "$PKG"; home
}

# ----------------------------------------------------------------------------------------- optional: unit tests
phase_unit() {
  hdr "unit  FluidPhysicsTest (pure JVM)"
  local G=./gradlew; [ -x "$G" ] || G="$(command -v gradle || true)"
  if [ -z "$G" ]; then skip "no ./gradlew (run 'gradle wrapper') and no gradle on PATH"; return; fi
  if "$G" --console=plain :app:testDebugUnitTest --tests 'dev.meniscus.app.FluidPhysicsTest'; then ok "FluidPhysicsTest: all proofs passed"; else bad "FluidPhysicsTest failed (see Gradle output / app/build/reports/tests)"; fi
}

# ----------------------------------------------------------------------------------------- main
echo "Meniscus verify_release  $(date '+%Y-%m-%d %H:%M:%S')  pkg=$PKG  phases: $PHASES"

[ "$DO_UNIT" = 1 ] && phase_unit

NEED_DEV=0; for p in tap gfx leak crash; do want "$p" && NEED_DEV=1; done
if [ "$NEED_DEV" = 1 ]; then
  hdr "device bootstrap"
  if device_init; then
    discover_touch || true
    if "${ADB[@]}" shell run-as "$PKG" true >/dev/null 2>&1; then HAVE_RUNAS=1; echo "run-as: available (debuggable build): modes can be switched automatically"; else echo "run-as: unavailable (release build)"; fi
  else
    NEED_DEV=0; for p in tap gfx leak crash; do want "$p" && skip "device phase '$p' not run: device bootstrap failed"; done
  fi
fi

want tap  && [ "$NEED_DEV" = 1 ] && phase_tap
want gfx  && [ "$NEED_DEV" = 1 ] && phase_gfx
want leak && [ "$NEED_DEV" = 1 ] && phase_leak
want crash && [ "$NEED_DEV" = 1 ] && phase_crash
want apk  && phase_apk

# ----------------------------------------------------------------------------------------- report
{
  echo "# Meniscus verification report"
  echo
  echo "Generated $(date '+%Y-%m-%d %H:%M:%S') by verify_release.sh. Device: $([ "$HAVE_DEV" = 1 ] && sh_ getprop ro.product.model || echo n/a)"
  echo
  echo "| Metric | Samples | Min | Median | p95 | Max | Budget (ms) |"
  echo "|---|---|---|---|---|---|---|"
  printf '%s' "$RPT_ROWS" | grep -E '^\| (Single|3-finger)' || true
  echo
  echo "| Refresh | Mode | Idle frames | Interaction frames | Janky |"
  echo "|---|---|---|---|---|"
  printf '%s' "$RPT_ROWS" | grep -E '^\| (120|144) Hz' || true
  echo
  echo "| Leak metric | Baseline KB (cycle 10) | Final KB | Delta KB |"
  echo "|---|---|---|---|"
  printf '%s' "$RPT_ROWS" | grep -E '^\| (Graphics|Native|SurfaceFlinger|dmabuf)' || true
  echo
  echo "| APK | Value |"
  echo "|---|---|"
  printf '%s' "$RPT_ROWS" | grep -E '^\| (APK size|Permissions|DEX namespaces)' || true
} > "$REPORT"

hdr "summary"
printf 'PASS %d   FAIL %d   WARN %d   SKIP %d   (report: %s)\n' "$NPASS" "$NFAIL" "$NWARN" "$NSKIP" "$REPORT"
[ "$NFAIL" -eq 0 ] && { echo "${G}RELEASE VERIFIED${N}"; exit 0; }
echo "${R}RELEASE REJECTED${N}"; exit 1
