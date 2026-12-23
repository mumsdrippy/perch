#!/bin/sh
# Builds Perch.apk without Android Studio, using Ubuntu/Debian packages only:
#   sudo apt install openjdk-21-jdk-headless aapt apksigner zipalign dalvik-exchange android-sdk-platform-23 android-framework-res
set -e
cd "$(dirname "$0")"
SRC=app/src/main OUT=build JAR=/usr/lib/android-sdk/platforms/android-23/android.jar RES=/usr/share/android-framework-res/framework-res.apk
VERSION=${VERSION:-1.2} CODE=${CODE:-4}
rm -rf $OUT; mkdir -p $OUT/gen $OUT/classes
sed 's/<manifest /<manifest package="app.perch" /' $SRC/AndroidManifest.xml > $OUT/AndroidManifest.xml
aapt package -f -m -J $OUT/gen -M $OUT/AndroidManifest.xml -S $SRC/res -I $RES
javac -nowarn -Xlint:-options -source 8 -target 8 -bootclasspath $JAR -d $OUT/classes $(find $SRC/java $OUT/gen -name '*.java')
dalvik-exchange --dex --min-sdk-version=23 --output=$OUT/classes.dex $OUT/classes
aapt package -f -M $OUT/AndroidManifest.xml -S $SRC/res -A $SRC/assets -I $RES -0 arsc -0 woff2 \
  --min-sdk-version 23 --target-sdk-version 34 --version-code $CODE --version-name $VERSION -F $OUT/raw.apk
(cd $OUT && aapt add -k raw.apk classes.dex > /dev/null)
zipalign -f 4 $OUT/raw.apk $OUT/aligned.apk
# The same key must sign every update, or Android refuses to install over the old version.
[ -f signing.jks ] || keytool -genkeypair -keystore signing.jks -storepass perchcam -keypass perchcam -alias perch -keyalg RSA -keysize 2048 -validity 10000 -dname CN=Perch 2>/dev/null
apksigner sign --ks signing.jks --ks-pass pass:perchcam --out $OUT/Perch.apk $OUT/aligned.apk
echo "Built $OUT/Perch.apk"
