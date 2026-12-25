#!/bin/bash
set -e
cd "$(dirname "$0")"
export JAVA_HOME="$HOME/opt/jdk-17"
export ANDROID_HOME="$HOME/Android/Sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export GRADLE_USER_HOME="$HOME/gradle-home"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"
export GRADLE_OPTS="-Xmx1536m -XX:MaxMetaspaceSize=512m -Djava.net.preferIPv4Stack=true"
# Trust the VM's egress CA in a project-local copy of the JDK truststore.
ca=/usr/local/share/ca-certificates/hatch-egress-ca.crt
if [[ -r "$ca" ]]; then
  trust="$PWD/.gradle/egress-cacerts"
  if [[ ! -f "$trust" || "$ca" -nt "$trust" || "$JAVA_HOME/lib/security/cacerts" -nt "$trust" ]]; then
    mkdir -p "$(dirname "$trust")"
    cp "$JAVA_HOME/lib/security/cacerts" "$trust.tmp"
    "$JAVA_HOME/bin/keytool" -importcert -noprompt -alias xueye-build-egress -file "$ca" -keystore "$trust.tmp" -storepass changeit
    mv "$trust.tmp" "$trust"
  fi
  export GRADLE_OPTS="$GRADLE_OPTS -Djavax.net.ssl.trustStore=$trust"
fi
exec "$HOME/opt/gradle-8.10.2/bin/gradle" --no-daemon   -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=18080   -Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=18080   "$@"
