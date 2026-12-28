# Building YINIXNetwork

Requires Java 25 and the Gradle wrapper. From the project root:

```powershell
./gradlew.bat shadowJar check build --no-daemon
```

The verified shaded plugin JAR is written to `build/libs/YINIXNetwork-<version>.jar`.
If Gradle's native cache is damaged, set `GRADLE_USER_HOME` to a writable clean directory before running the wrapper.
