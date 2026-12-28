# Building YINIX Network

Requires Java 17+ and the Gradle wrapper. From the project root:

```powershell
$env:JAVA_HOME = "C:\Program Files\Java\jdk-27.0.1.1"
./gradlew.bat test checkNoHardcodedMessages shadowJar verifyShadedJar --no-daemon
```

If Gradle's native cache is damaged, set `GRADLE_USER_HOME` to a writable clean
directory before running the wrapper. Never assemble or patch a release JAR by hand.
