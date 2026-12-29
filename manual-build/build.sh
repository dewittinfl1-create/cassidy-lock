#!/bin/bash
# Daemon-free build of Cassidy Lock v1.3.7 (public name: "App Locker").
#
# Signing: the keystore is NOT in this repository. Set KEYSTORE_FILE
# (path to your keystore), KS_PASS (keystore password), KEY_PASS (key
# password) and optionally KS_KEY_ALIAS in the environment before
# running. TOOLCHAIN can point at a directory holding sdk/ + jdk/ +
# gradle-home/ + m2repo/ (defaults to <repo>/toolchain, which is
# git-ignored and not shipped).
#
# Daemon-free rebuild of Cassidy Lock v1.3.7 — the bounce-loop fix
# (Chris's field report, Dec 29, 2026, 09:03 ET: after unlocking and
# reading a notification inside the app, the relock re-held our
# returned copy and the placeholder + tone fired AGAIN for the
# already-read item). Two changes, both in NotificationGuardService
# + one call in LockWatchService: (1) a returned item is NEVER
# re-held — the v1.3.2 re-hold path is deleted and every sweep skips
# our own posts outright, the persisted RETURNED set being the mark;
# (2) when a protected app is opened under a live unlock session,
# its returned shade copies are cancelled (cancelReturnedCopies) —
# he is reading the originals in the app. Everything else is
# v1.3.6 byte-stable: hold/return for first-time notifications,
# placeholder behaviour for genuinely new holds, retention 50/7
# days, exemptions, Security → Notifications. No manifest change
# beyond the version, no new permissions; on top of the v1.3.6
# build.
# Same single-process AGP-steps method as v1.1/v1.2.x/v1.3.0 (see
# build-v122.sh header for why Gradle can't run here). Differences from
# the v1.3.0 script:
#  - versionCode 13 / versionName 1.3.7
#  - the injected AdminReceiver label says "uninstall deterrent"
#    (Dot Round 7 rename); no other manifest changes — the permission
#    set is identical to v1.3.0.
#  - the python step additionally injects the v1.3.0 manifest additions:
#    5 new permissions (CAMERA, ACCESS_WIFI_STATE, NEARBY_WIFI_DEVICES,
#    BLUETOOTH_CONNECT, BLUETOOTH≤30) + the front-camera feature, and all
#    new components (Shield/Security/Selfies/History/Profiles/ProfileEdit/
#    NewApps/Recovery activities, NotificationGuardService, AdminReceiver,
#    NewAppReceiver, LockTileService, DetectAccessibilityService)
#  - fresh-compiles every new or changed layout, the two new res/xml
#    resources, and ALL of res/values (strings.xml gained a11y_desc +
#    admin_desc), excluding the corresponding stale merged flats
#    (5 layouts + values_values.arsc.flat)
set -euo pipefail
FLAVOR=$1            # personal | public
P=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
TOOLCHAIN=${TOOLCHAIN:-$TOOLCHAIN}
BT=$TOOLCHAIN/sdk/build-tools/35.0.0
AJ=$TOOLCHAIN/sdk/platforms/android-35/android.jar
JDK=$TOOLCHAIN/jdk/bin
export PATH="$JDK:$PATH"
IM=$P/app/build/intermediates
if [ "$FLAVOR" = personal ]; then VAR=personalRelease; APPID=com.dewitt.cassidylock; PE=true; V1APK=$P/cassidy-lock-v1.apk; OUT=$P/cassidy-lock-v1.3.7.apk;
else VAR=publicRelease; APPID=com.dewitt.cassidylock.public; PE=false; V1APK=$P/app/build/outputs/apk/public/release/app-public-release.apk; OUT=$P/app/build/outputs/apk/public/release/app-public-release-v1.3.7.apk; fi
W=$P/manual-build/$FLAVOR; rm -rf $W; mkdir -p $W/gen $W/classes $W/flats

echo "== [$FLAVOR] manifest edit"
MM=$(find $IM/merged_manifest/$VAR -name AndroidManifest.xml)
sed -e 's/android:versionCode="1"/android:versionCode="13"/' \
    -e 's/android:versionName="1.0"/android:versionName="1.3.7"/' \
    "$MM" > $W/AndroidManifest.xml
python3 - "$W/AndroidManifest.xml" <<'PYEOF'
import sys
p = sys.argv[1]
s = open(p).read()
s = s.replace('    <application\n        android:allowBackup="false"',
              '    <application\n        android:name="com.dewitt.cassidylock.CassidyLockApp"\n        android:allowBackup="false"\n        android:dataExtractionRules="@xml/data_extraction_rules"', 1)
# CrashActivity deliberately uses a FRAMEWORK theme, not the app's Material3
# theme: if theme inflation is ever the crash, the recovery screen must not
# depend on the thing that broke (Dot Round 1, item 1).
crash = '''        <activity
            android:name="com.dewitt.cassidylock.CrashActivity"
            android:exported="false"
            android:label="Crash report"
            android:theme="@android:style/Theme.Material.NoActionBar" />
'''
marker = '        <activity\n            android:name="com.dewitt.cassidylock.GateActivity"'
assert marker in s
s = s.replace(marker, crash + marker, 1)
# v1.2.2: BootReceiver also restarts the watcher after an in-place app
# update (ACTION_MY_PACKAGE_REPLACED) — an update kills the watcher
# process and nothing brought it back. The action line is unique to
# BootReceiver's intent-filter in the merged manifest.
boot = '<action android:name="android.intent.action.BOOT_COMPLETED" />'
assert s.count(boot) == 1
s = s.replace(boot, boot + '\n                <action android:name="android.intent.action.MY_PACKAGE_REPLACED" />', 1)

# ---- v1.3.0: new permissions, inserted just before <application ----
perms = '''    <uses-permission android:name="android.permission.CAMERA" />
    <uses-feature android:name="android.hardware.camera.front" android:required="false" />
    <uses-permission android:name="android.permission.ACCESS_WIFI_STATE" />
    <uses-permission
        android:name="android.permission.NEARBY_WIFI_DEVICES"
        android:usesPermissionFlags="neverForLocation" />
    <uses-permission android:name="android.permission.BLUETOOTH_CONNECT" />
    <uses-permission
        android:name="android.permission.BLUETOOTH"
        android:maxSdkVersion="30" />

'''
app_marker = '    <application'
assert app_marker in s
s = s.replace(app_marker, perms + app_marker, 1)

# ---- v1.3.0: new components, inserted just before </application> ----
components = '''        <activity
            android:name="com.dewitt.cassidylock.ShieldActivity"
            android:excludeFromRecents="true"
            android:exported="false"
            android:launchMode="singleInstance"
            android:noHistory="true"
            android:theme="@style/LockTheme" />

        <activity
            android:name="com.dewitt.cassidylock.SecurityActivity"
            android:exported="false"
            android:label="Security" />

        <activity
            android:name="com.dewitt.cassidylock.SelfiesActivity"
            android:exported="false"
            android:label="Intruder selfies" />

        <activity
            android:name="com.dewitt.cassidylock.HistoryActivity"
            android:exported="false"
            android:label="Unlock history" />

        <activity
            android:name="com.dewitt.cassidylock.ProfilesActivity"
            android:exported="false"
            android:label="Lock profiles" />

        <activity
            android:name="com.dewitt.cassidylock.ProfileEditActivity"
            android:exported="false"
            android:label="Edit profile" />

        <activity
            android:name="com.dewitt.cassidylock.NewAppsActivity"
            android:exported="false"
            android:label="New apps" />

        <activity
            android:name="com.dewitt.cassidylock.RecoveryActivity"
            android:exported="false"
            android:label="Recovery code" />

        <service
            android:name="com.dewitt.cassidylock.NotificationGuardService"
            android:exported="false"
            android:label="Cassidy Lock notification guard"
            android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE" >
            <intent-filter>
                <action android:name="android.service.notification.NotificationListenerService" />
            </intent-filter>
        </service>

        <receiver
            android:name="com.dewitt.cassidylock.AdminReceiver"
            android:description="@string/admin_desc"
            android:exported="false"
            android:label="Cassidy Lock uninstall deterrent"
            android:permission="android.permission.BIND_DEVICE_ADMIN" >
            <meta-data
                android:name="android.app.device_admin"
                android:resource="@xml/device_admin" />
            <intent-filter>
                <action android:name="android.app.action.DEVICE_ADMIN_ENABLED" />
            </intent-filter>
        </receiver>

        <receiver
            android:name="com.dewitt.cassidylock.NewAppReceiver"
            android:enabled="true"
            android:exported="false" >
            <intent-filter>
                <action android:name="android.intent.action.PACKAGE_ADDED" />
                <data android:scheme="package" />
            </intent-filter>
        </receiver>

        <service
            android:name="com.dewitt.cassidylock.LockTileService"
            android:exported="true"
            android:icon="@mipmap/ic_launcher"
            android:label="Lock all now"
            android:permission="android.permission.BIND_QUICK_SETTINGS_TILE" >
            <intent-filter>
                <action android:name="android.service.quicksettings.action.QS_TILE" />
            </intent-filter>
        </service>

        <service
            android:name="com.dewitt.cassidylock.DetectAccessibilityService"
            android:exported="false"
            android:label="Cassidy Lock instant detection"
            android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE" >
            <intent-filter>
                <action android:name="android.accessibilityservice.AccessibilityService" />
            </intent-filter>
            <meta-data
                android:name="android.accessibilityservice"
                android:resource="@xml/accessibility_config" />
        </service>

'''
close_marker = '    </application>'
assert close_marker in s
s = s.replace(close_marker, components + close_marker, 1)
open(p, 'w').write(s)
print("manifest edited ok (v1.3.0 injections applied)")
PYEOF

echo "== [$FLAVOR] compile new resources + link"
RES=$P/app/src/main/res
$BT/aapt2 compile -o $W/flats \
  $RES/layout/activity_crash.xml $RES/xml/data_extraction_rules.xml \
  $RES/layout/activity_settings.xml $RES/layout/activity_main.xml \
  $RES/layout/activity_gate.xml $RES/layout/activity_app_list.xml \
  $RES/layout/item_app.xml \
  $RES/layout/activity_shield.xml $RES/layout/activity_security.xml \
  $RES/layout/activity_selfies.xml $RES/layout/activity_history.xml \
  $RES/layout/activity_profiles.xml $RES/layout/activity_profile_edit.xml \
  $RES/layout/activity_new_apps.xml $RES/layout/activity_recovery.xml \
  $RES/layout/item_selfie.xml $RES/layout/item_history.xml \
  $RES/layout/item_profile.xml $RES/layout/item_new_app.xml \
  $RES/xml/device_admin.xml $RES/xml/accessibility_config.xml \
  $RES/values/strings_v130.xml
RJAR=$(find $IM/compile_and_runtime_not_namespaced_r_class_jar/$VAR -name R.jar)
EXTRA=$(unzip -l "$RJAR" | awk '{print $4}' | grep '/R\.class$' | sed 's|/R\.class$||; s|/|.|g' | grep -v '^com\.dewitt\.cassidylock$' | sort -u | paste -sd: -)
# NOTE: values_values.arsc.flat is NOT excluded — AGP's merged values
# flat carries every library's default values too, not just the app's;
# the v1.3.0 strings live in their own file (strings_v130.xml, compiled
# fresh above) precisely so this flat stays untouched.
FLATS=$(find $IM/merged_res/$VAR -name '*.flat' \
  ! -name 'layout_activity_settings.xml.flat' \
  ! -name 'layout_activity_main.xml.flat' \
  ! -name 'layout_activity_gate.xml.flat' \
  ! -name 'layout_activity_app_list.xml.flat' \
  ! -name 'layout_item_app.xml.flat')
LIBFLATS=$(find $TOOLCHAIN/gradle-home/caches/8.10.2/transforms -name '*.flat')
SID=$(find $IM/stable_resource_ids_file/$VAR -name stableIds.txt)
$BT/aapt2 link -o $W/base.apk -I "$AJ" --manifest $W/AndroidManifest.xml \
  --java $W/gen --custom-package com.dewitt.cassidylock --extra-packages "$EXTRA" \
  --output-text-symbols $W/symbols.txt \
  --stable-ids "$SID" \
  $FLATS $LIBFLATS $W/flats/*.flat

echo "== [$FLAVOR] BuildConfig"
cat > $W/BuildConfig.java <<EOF
package com.dewitt.cassidylock;
public final class BuildConfig {
  public static final boolean DEBUG = false;
  public static final String APPLICATION_ID = "$APPID";
  public static final String BUILD_TYPE = "release";
  public static final String FLAVOR = "$FLAVOR";
  public static final int VERSION_CODE = 13;
  public static final String VERSION_NAME = "1.3.7";
  public static final String EDITION_NAME = "$FLAVOR";
  public static final boolean PERSONAL_EDITION = $PE;
}
EOF

echo "== [$FLAVOR] javac app sources + generated R"
# Classpath: exact resolved artifacts from AGP's transforms cache first
# (AAR classes.jars + plain runtime jars), then kotlin-stdlib/annotation,
# then every plain jar in the local repo as a fallback tail (fills plain-jar
# deps like lifecycle-common). Earlier entries win on duplicates.
TC=$TOOLCHAIN/gradle-home/caches/8.10.2/transforms
AARCP=$(find $TC -path '*transformed*' -name 'classes.jar' | paste -sd: -)
DEPSCP=$(find $TC -name '*-runtime.jar' ! -name 'instrumented-*' | paste -sd: -)
KS=$(find $TOOLCHAIN/m2repo -path '*kotlin-stdlib/1.8.22*' -name 'kotlin-stdlib-1.8.22.jar' | head -1)
ANN=$(find $TOOLCHAIN/m2repo -path '*androidx/annotation/*' -name 'annotation-1.*.jar' ! -name '*sources*' | sort -V | tail -1)
M2ALL=$(find $TOOLCHAIN/m2repo -name '*.jar' ! -name '*sources*' ! -name '*javadoc*' ! -path '*com/android/tools*' ! -path '*org/jetbrains/kotlin/kotlin-stdlib/1.6*' | paste -sd: -)
DEPSCP="$DEPSCP:$KS:$ANN:$M2ALL"
find $P/app/src/main/java -name '*.java' > $W/sources.txt
find $W/gen -name 'R.java' >> $W/sources.txt
echo $W/BuildConfig.java >> $W/sources.txt
$JDK/javac -source 17 -target 17 -XDstringConcat=inline -nowarn -encoding UTF-8 \
  -cp "$AJ:$AARCP:$DEPSCP" -d $W/classes @$W/sources.txt
$JDK/jar cf $W/appclasses.jar -C $W/classes .

echo "== [$FLAVOR] d8 merge (app classes + v1 external-libs dex)"
EXTDEX=$(find $IM/external_libs_dex/$VAR -name classes.dex)
mkdir -p $W/finaldex
$JDK/java -cp $BT/lib/d8.jar com.android.tools.r8.D8 --release --min-api 26 \
  --lib "$AJ" --output $W/finaldex $W/appclasses.jar "$EXTDEX"

echo "== [$FLAVOR] package + sign"
cp $W/base.apk $W/out.apk
# Carry over v1's library java-resources (META-INF/*.version,
# DebugProbesKt.bin, baseline profiles); old signature files excluded.
mkdir -p $W/extra && cd $W/extra
unzip -o -q "$V1APK" 'META-INF/*.version' 'DebugProbesKt.bin' 'assets/dexopt/*' 'META-INF/com/android/build/gradle/app-metadata.properties' 2>/dev/null || true
cd $W/finaldex && zip -q $W/out.apk classes*.dex
cd $W/extra && find . -type f | while read f; do zip -q $W/out.apk "${f#./}"; done
$BT/zipalign -f -p 4 $W/out.apk $W/aligned.apk
$BT/apksigner sign --ks "${KEYSTORE_FILE:-$P/release.keystore}" --ks-pass "pass:${KS_PASS:?set KS_PASS to the keystore password}" \
  --key-pass "pass:${KEY_PASS:?set KEY_PASS to the key password}" --ks-key-alias "${KS_KEY_ALIAS:-cassidylock}" --out "$OUT" $W/aligned.apk
echo "== [$FLAVOR] DONE -> $OUT"
