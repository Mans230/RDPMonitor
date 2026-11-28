plugins { id("com.android.application") }

android {
    namespace = "io.github.mans230.rdpmonitor.effectreview"
    compileSdk = 36
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    defaultConfig {
        applicationId = "io.github.mans230.rdpmonitor.effectreview"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }
}

abstract class BuildEffectUi : Exec() {
    @get:OutputDirectory
    abstract val assetsDirectory: DirectoryProperty
}

val web = layout.projectDirectory.dir("web")
val npmCommand = if (System.getProperty("os.name").startsWith("Windows")) {
    listOf("cmd.exe", "/d", "/c", "npm.cmd")
} else {
    listOf("npm")
}

val installWebDependencies by tasks.registering(Exec::class) {
    workingDir(web)
    commandLine(npmCommand + listOf("ci", "--no-audit", "--no-fund"))
    inputs.files(web.file("package.json"), web.file("package-lock.json"))
    outputs.dir(web.dir("node_modules"))
}

val buildEffectUi by tasks.registering(BuildEffectUi::class) {
    dependsOn(installWebDependencies)
    workingDir(web)
    assetsDirectory.set(layout.buildDirectory.dir("generated/effect-ui"))
    commandLine(npmCommand + listOf("run", "build", "--", "--outDir", assetsDirectory.get().asFile.absolutePath, "--emptyOutDir"))
    inputs.dir(web.dir("src"))
    inputs.files(web.file("index.html"), web.file("tsconfig.json"), web.file("vite.config.js"))
    inputs.files(web.file("package.json"), web.file("package-lock.json"))
}

androidComponents {
    beforeVariants(selector().withBuildType("release")) { it.enable = false }
    onVariants(selector().withBuildType("debug")) { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(buildEffectUi, BuildEffectUi::assetsDirectory)
    }
}
