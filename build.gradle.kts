import java.util.jar.JarFile

plugins {
    java
    id("com.gradleup.shadow") version "9.2.2"
}

group = property("group")!!
version = property("version")!!

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://repo.opencollab.dev/main/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT")
    compileOnly("org.geysermc.floodgate:api:2.2.3-SNAPSHOT")

    implementation("net.dv8tion:JDA:5.3.0") {
        exclude(module = "opus-java")
    }
    implementation("com.zaxxer:HikariCP:6.2.1")
    implementation("org.xerial:sqlite-jdbc:3.49.1.0")
    implementation("org.mariadb.jdbc:mariadb-java-client:3.5.2")
    implementation("com.github.ben-manes.caffeine:caffeine:3.2.0")

    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(25)
}

tasks.test {
    useJUnitPlatform()
}

val checkNoHardcodedMessages by tasks.registering {
    group = "verification"
    description = "Fails when common player-facing or Discord message calls use hardcoded string literals."
    val javaSources = fileTree("src/main/java") { include("**/*.java") }
    inputs.files(javaSources)
    doLast {
        val patterns = listOf(
            Regex("\\.sendMessage\\s*\\(\\s*\""),
            Regex("\\.reply\\s*\\(\\s*\""),
            Regex("\\.setDescription\\s*\\(\\s*\""),
            Regex("\\.setTitle\\s*\\(\\s*\""),
            Regex("\\.setFooter\\s*\\(\\s*\""),
            Regex("\\.setAuthor\\s*\\(\\s*\""),
            Regex("\\bBukkit\\.broadcast\\s*\\(\\s*\""),
            Regex("\\bCommands\\.slash\\s*\\([^,]+,\\s*\""),
            Regex("\\bOptionData\\s*\\([^,]+,[^,]+,\\s*\""),
            Regex("\\bButton\\.(?:primary|secondary|success|danger)\\s*\\([^,]+,\\s*\""),
            Regex("\\bModal\\.create\\s*\\([^,]+,\\s*\""),
            Regex("\\bTextInput\\.create\\s*\\([^,]+,\\s*\"")
        )
        val offenders = javaSources.files.flatMap { source ->
            val lines = source.readLines()
            lines.mapIndexedNotNull { index, line ->
                if (patterns.any { it.containsMatchIn(line) }) "${source.relativeTo(projectDir)}:${index + 1}: $line" else null
            }
        }
        check(offenders.isEmpty()) { "Hardcoded user-facing messages found:\n${offenders.joinToString("\n")}" }
    }
}

tasks.check { dependsOn(checkNoHardcodedMessages) }

tasks.processResources {
    val props = mapOf("version" to project.version.toString())
    inputs.properties(props)
    filteringCharset = "UTF-8"
    filesMatching("plugin.yml") {
        expand(props)
    }
}

tasks.shadowJar {
    archiveBaseName.set("YINIXNetwork")
    archiveClassifier.set("")
    archiveVersion.set(project.version.toString())
    destinationDirectory.set(layout.buildDirectory.dir("libs"))

    relocate("net.dv8tion.jda", "net.yinix.libs.jda")
    relocate("okhttp3", "net.yinix.libs.okhttp3")
    relocate("okio", "net.yinix.libs.okio")
    relocate("com.zaxxer.hikari", "net.yinix.libs.hikari")
    relocate("com.github.benmanes.caffeine", "net.yinix.libs.caffeine")
    relocate("org.mariadb.jdbc", "net.yinix.libs.mariadb")

    mergeServiceFiles()
}

// The regular jar task omits runtime dependencies and must not be mistaken for the plugin artifact.
tasks.jar {
    enabled = false
}

val verifyShadedJar by tasks.registering {
    group = "verification"
    description = "Checks the shaded plugin contains required runtime classes and relocated Hikari linkage."
    dependsOn(tasks.shadowJar)
    doLast {
        val archive = tasks.shadowJar.get().archiveFile.get().asFile
        check(archive.isFile) { "Shaded plugin JAR was not created: ${archive.name}" }
        val requiredEntries = listOf(
            "net/yinix/libs/jda/api/JDA.class",
            "net/yinix/libs/hikari/HikariConfig.class",
            "org/sqlite/JDBC.class",
            "net/yinix/libs/mariadb/Driver.class"
        )
        JarFile(archive).use { jar ->
            val missing = requiredEntries.filter { jar.getJarEntry(it) == null }
            check(missing.isEmpty()) { "Shaded plugin is missing required classes: ${missing.joinToString()}" }

            val managerEntry = jar.getJarEntry("net/yinix/network/storage/DatabaseManager.class")
                ?: error("Shaded plugin is missing DatabaseManager.class")
            val managerBytecode = jar.getInputStream(managerEntry).use {
                String(it.readBytes(), Charsets.ISO_8859_1)
            }
            check("net/yinix/libs/hikari/HikariConfig" in managerBytecode) {
                "DatabaseManager does not link to relocated Hikari classes"
            }
            check("com/zaxxer/hikari/HikariConfig" !in managerBytecode) {
                "DatabaseManager contains an unrelocated Hikari reference"
            }
        }
        logger.lifecycle("Verified shaded plugin classes in ${archive.name}")
    }
}

tasks.build {
    dependsOn(verifyShadedJar)
}
