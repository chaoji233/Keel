import com.sun.tools.attach.VirtualMachine

plugins {
    id("keel.java-library")
}

description = "Netty integration: QUIC channels, the session codec and transport selection."

dependencies {
    api(project(":java:core"))
    // Provided by Minecraft at runtime. Test the earlier 4.1 releases separately.
    compileOnly(libs.netty.transport)
    compileOnly(libs.netty.codec)
    compileOnly(libs.netty.handler)
    testImplementation(libs.netty.transport)
    testImplementation(libs.netty.codec)
    testImplementation(libs.netty.handler)
}

// 1.7.10 needs different Netty method descriptors. Compile the same QUIC channel
// against its exact game library and omit login queries introduced in Minecraft 1.13.
val netty40 by sourceSets.creating
tasks.named<JavaCompile>(netty40.compileJavaTaskName) {
    source(fileTree("src/main/java") {
        exclude("**/NettyTransport.java", "**/FallbackConnector.java", "**/TcpLogin.java", "**/TcpStream.java",
            "**/TcpGame*.java")
    })
}
dependencies {
    add(netty40.implementationConfigurationName, project(":java:core"))
    add(netty40.compileOnlyConfigurationName, "io.netty:netty-all:4.2.22.Final@jar")
}
val netty40Jar by tasks.registering(Jar::class) {
    archiveClassifier = "netty40"
    from(netty40.output)
}
configurations.consumable("netty40Elements") { outgoing.artifact(netty40Jar) }

// Use Minecraft's actual libraries in separate test JVMs. Never add them to the mod jar.
val legacyTest by sourceSets.creating
configurations[legacyTest.implementationConfigurationName].extendsFrom(configurations.implementation.get())
dependencies {
    add(legacyTest.implementationConfigurationName, netty40.output)
    add(legacyTest.implementationConfigurationName, "io.netty:netty-all:4.2.22.Final@jar")
    add(legacyTest.implementationConfigurationName, platform(libs.junit.bom))
    add(legacyTest.implementationConfigurationName, libs.junit.jupiter)
    add(legacyTest.runtimeOnlyConfigurationName, libs.junit.launcher)
}
val testNetty40 by tasks.registering(Test::class) {
    testClassesDirs = legacyTest.output.classesDirs
    classpath = legacyTest.runtimeClasspath
}
tasks.check { dependsOn(testNetty40) }

// 4.2 moved the VarInt frame codecs used by the test pipelines into a separate module.
for (version in listOf("4.1.9", "4.1.25", "4.1.68", "4.1.77", "4.1.82", "4.1.115", "4.1.118", "4.2.7", "4.2.15", "4.2.16", "4.2.19")) {
    val gameNetty = when (version) {
        "4.1.9", "4.1.25", "4.1.68" -> configurations.detachedConfiguration(dependencies.create("io.netty:netty-all:$version.Final@jar"))
        else -> configurations.detachedConfiguration(
            dependencies.create("io.netty:netty-handler:$version.Final"),
            dependencies.create("io.netty:netty-codec${if (version.startsWith("4.2.")) "-protobuf" else ""}:$version.Final"),
        )
    }
    val verify = tasks.register<Test>("testNetty${version.replace(".", "")}") {
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath.filter { !it.name.startsWith("netty-") } + gameNetty
        systemProperty("keel.fixtures", rootProject.file("native/crates/keel-tools/tests/fixtures"))
    }
    tasks.check { dependsOn(verify) }
}

// TraceWriterTest compares its output with the fixture read by keel-tools' Rust tests.
// Regenerate it with `./gradlew :java:netty:test -PupdateFixtures`.
tasks.test {
    val fixtures = rootProject.layout.projectDirectory.dir("native/crates/keel-tools/tests/fixtures")
    systemProperty("keel.fixtures", fixtures.asFile.absolutePath)
    if (providers.gradleProperty("updateFixtures").isPresent) {
        systemProperty("keel.updateFixtures", "true")
    }
}

// Run against a separately started local server through keel-netsim.
tasks.register<JavaExec>("chunkLoadProbe") {
    group = "verification"
    description = "Measure stream bytes and play ping during chunk loading on a local offline 1.21.1 server."
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.keel.netty.benchmark.ChunkLoadProbe")
    systemProperty("keel.probe.vanilla", providers.gradleProperty("probeVanilla").getOrElse("false"))
    systemProperty("keel.probe.tcp", providers.gradleProperty("probeTcp").getOrElse("false"))
    systemProperty("keel.probe.actions", providers.gradleProperty("probeActions").getOrElse("false"))
    systemProperty("keel.probe.rounds", providers.gradleProperty("probeRounds").getOrElse("1"))
    providers.gradleProperty("probeCacheDir").orNull?.let { systemProperty("keel.probe.cacheDir", rootProject.file(it)) }
    systemProperty("keel.probe.players", providers.gradleProperty("probePlayers").getOrElse("1"))
    providers.gradleProperty("probeServerPid").orNull?.let { pid ->
        doFirst {
            val vm = VirtualMachine.attach(pid)
            try {
                systemProperty("keel.probe.jmx", vm.startLocalManagementAgent())
            } finally {
                vm.detach()
            }
        }
    }
    providers.gradleProperty("probeSecondPort").orNull?.let { systemProperty("keel.probe.secondPort", it) }
    systemProperty("keel.probe.flight", providers.gradleProperty("probeFlight").getOrElse("false"))
    providers.gradleProperty("probePlaySeconds").orNull?.let { systemProperty("keel.probe.playSeconds", it) }
    providers.gradleProperty("probeSecondConfig").orNull?.let {
        systemProperty("keel.probe.secondConfig", rootProject.file(it))
    }
    args(providers.gradleProperty("probePort").getOrElse("25566"))
    args(providers.gradleProperty("probeChunks").getOrElse("160"))
    providers.gradleProperty("probeConfig").orNull?.let { args(rootProject.file(it)) }
}
