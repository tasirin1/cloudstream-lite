plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.lint) apply false
    alias(libs.plugins.android.multiplatform.library) apply false
    alias(libs.plugins.buildkonfig) apply false // Universal build config
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.compose.multiplatform) apply false
}

// Gerbang audit statis Kotlin di CI (tugas :detekt, workflow
// .github/workflows/detekt.yml). detekt 1.23.8 adalah rilis stabil
// terakhir jalur 1.x (2.0 masih alpha), tetapi plugin Gradle-nya
// dibangun untuk Gradle 8.12.1/Kotlin 2.0.21 sedangkan repo ini
// memakai Gradle 9.4.1/Kotlin 2.4.0/AGP 9.1.1 — memasang plugin di
// akar berisiko merusak konfigurasi semua build. Karena itu detekt
// dijalankan sebagai CLI mandiri (versi, aturan, config, dan baseline
// yang sama) lewat JavaExec; tidak ada plugin yang diterapkan dan
// perilaku aplikasi/build tidak berubah.
// Cakupan: seluruh sumber Kotlin app (main/test/androidTest),
// library, dan shared, plus skrip build .kts.
val detektCli = configurations.create("detektCli") {
    isCanBeConsumed = false
    isCanBeResolved = true
}

dependencies {
    detektCli("io.gitlab.arturbosch.detekt:detekt-cli:1.23.8")
}

val detektArgs = listOf(
    "--input", listOf(
        "app/src/main/java",
        "app/src/test/java",
        "app/src/androidTest/java",
        "library/src",
        "shared/src",
        "build.gradle.kts",
        "settings.gradle.kts",
        "app/build.gradle.kts",
        "library/build.gradle.kts",
        "shared/build.gradle.kts"
    ).joinToString(","),
    "--config", "config/detekt/detekt.yml",
    "--build-upon-default-config",
    // Temuan lama tercatat di baseline; temuan BARU menggagalkan CI.
    "--baseline", "config/detekt/baseline.xml",
    "--excludes", "**/build/**",
    "--jvm-target", "11",
    "--report", "txt:build/reports/detekt/detekt.txt",
    "--report", "xml:build/reports/detekt/detekt.xml",
    "--report", "html:build/reports/detekt/detekt.html"
)

tasks.register<JavaExec>("detekt") {
    group = "verification"
    description = "Audit statis Kotlin (detekt 1.23.8); temuan baru di luar baseline menggagalkan CI."
    classpath = detektCli
    mainClass.set("io.gitlab.arturbosch.detekt.cli.Main")
    args(detektArgs)
}

tasks.register<JavaExec>("detektBaseline") {
    group = "verification"
    description = "Membuat ulang config/detekt/baseline.xml dari temuan detekt saat ini."
    classpath = detektCli
    mainClass.set("io.gitlab.arturbosch.detekt.cli.Main")
    args(detektArgs + "--create-baseline")
}
