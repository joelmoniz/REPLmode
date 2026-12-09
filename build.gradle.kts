// Build file for REPL Mode (Processing 4.3+).
//
//   gradle build         compile and assemble the mode into build/mode/REPLMode
//   gradle installMode   copy it into <sketchbook>/modes/REPLMode
//   gradle distZip       build/dist/REPLMode.zip (+ REPLMode.txt) for releases
//
// Set `processing.path` (and optionally `sketchbook.path`) in gradle.properties
// or pass them with -P. See README.md.

plugins {
    java
}

val modeName = "REPLMode"

fun prop(name: String): String? =
    (findProperty(name) as String?)?.takeIf { it.isNotBlank() }

val processingPath: File by lazy {
    val path = prop("processing.path") ?: System.getenv("PROCESSING_PATH")
        ?: throw GradleException(
            "Set processing.path in gradle.properties (or pass -Pprocessing.path=...) " +
            "to the folder of your Processing installation that contains lib/, core/ and modes/.")
    val dir = file(path)
    if (!dir.resolve("modes/java").isDirectory) {
        throw GradleException("$dir does not look like a Processing installation (no modes/java folder).")
    }
    dir
}

val javaModeFolder: File by lazy { processingPath.resolve("modes/java") }

val sketchbookPath: File by lazy {
    prop("sketchbook.path")?.let { file(it) } ?: run {
        val home = File(System.getProperty("user.home"))
        val os = System.getProperty("os.name").lowercase()
        if (os.contains("linux")) home.resolve("sketchbook") else home.resolve("Documents/Processing")
    }
}

// Processing 4 runs on Java 17; any JDK 17 or newer can build for it
tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
    options.encoding = "UTF-8"
}

sourceSets {
    main {
        java.setSrcDirs(listOf("src"))
        resources.setSrcDirs(emptyList<String>())
    }
}

dependencies {
    // Compile against the jars of the installed Processing: the PDE, core
    // and the Java mode. The layout changed between releases (pde.jar in 4.3,
    // app-*.jar from 4.4 on), so just pick up every jar except the bundled
    // JDK, the contributed/core libraries and the exporter's tools.
    compileOnly(fileTree(processingPath) {
        include("**/*.jar")
        exclude("java/**", "jdk/**", "**/runtime/**", "**/libraries/**",
                "**/application/**", "**/examples/**", "**/tools/**")
    })
}

tasks.jar {
    archiveFileName.set("$modeName.jar")
}

val modeDir = layout.buildDirectory.dir("mode/$modeName")

val assembleMode by tasks.registering(Sync::class) {
    group = "build"
    description = "Assembles the mode folder in build/mode/$modeName"
    into(modeDir)

    from(tasks.jar) { into("mode") }

    from("resources") {
        exclude("mode.properties")
    }
    from("resources/mode.properties") {
        filter { line ->
            line.replace("@@version@@", prop("mode.version") ?: "1")
                .replace("@@pretty-version@@", prop("mode.prettyVersion") ?: "dev")
                .replace("@@last-updated@@", System.currentTimeMillis().toString())
        }
    }
    from("license.txt")

    // JavaMode loads its keyword colouring and its completion/debugger icons
    // from the folder of the *current* mode, so ship the ones that belong to
    // the Processing version we compiled against.
    from(provider { javaModeFolder.resolve("keywords.txt") })
    from(provider { javaModeFolder.resolve("theme") }) { into("theme") }
}

tasks.assemble { dependsOn(assembleMode) }

tasks.register<Sync>("installMode") {
    group = "distribution"
    description = "Installs the mode into <sketchbook>/modes/$modeName"
    from(assembleMode)
    into(provider { sketchbookPath.resolve("modes/$modeName") })
    doLast { println("Installed into ${sketchbookPath.resolve("modes/$modeName")}. Restart Processing.") }
}

tasks.register<Zip>("distZip") {
    group = "distribution"
    description = "Builds build/dist/$modeName.zip and $modeName.txt for a contribution release"
    from(assembleMode) { into(modeName) }
    archiveFileName.set("$modeName.zip")
    destinationDirectory.set(layout.buildDirectory.dir("dist"))
    doLast {
        // Contribution Manager reads a copy of mode.properties next to the zip
        modeDir.get().file("mode.properties").asFile
            .copyTo(destinationDirectory.get().file("$modeName.txt").asFile, overwrite = true)
    }
}
