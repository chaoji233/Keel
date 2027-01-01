plugins {
    `kotlin-dsl`
}

dependencies {
    implementation(libs.asm.tree)
    implementation(libs.jsvg)
    implementation(libs.nightconfig.toml)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.test { useJUnitPlatform() }
