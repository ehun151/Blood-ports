import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// 与 bnodes 保持一致：固定 ASM 9.6，避免与 Java 25 不兼容
buildscript {
    configurations.classpath {
        resolutionStrategy {
            force("org.ow2.asm:asm:9.6")
            force("org.ow2.asm:asm-commons:9.6")
            force("org.ow2.asm:asm-tree:9.6")
            force("org.ow2.asm:asm-analysis:9.6")
            force("org.ow2.asm:asm-util:9.6")
        }
    }
    dependencies {
        classpath("org.ow2.asm:asm:9.6")
        classpath("org.ow2.asm:asm-commons:9.6")
        classpath("org.ow2.asm:asm-tree:9.6")
        classpath("org.ow2.asm:asm-analysis:9.6")
        classpath("org.ow2.asm:asm-util:9.6")
    }
}

// 插件版本
version = "0.0.1"

// JVM 目标版本（与 bnodes 保持一致）
val JVM = 25

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.3.0"
    id("com.gradleup.shadow") version "8.3.2"
}

repositories {
    gradlePluginPortal()

    maven { // paper
        url = uri("https://repo.papermc.io/repository/maven-public/")
    }

    maven { // squaremap
        url = uri("https://repo.jpenilla.xyz/snapshots/")
    }
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(JVM))
    }
}

dependencies {
    // Kotlin 标准库（shadow 进插件，与 bnodes 一致）
    compileOnly(platform("org.jetbrains.kotlin:kotlin-bom"))
    implementation("org.jetbrains.kotlin:kotlin-stdlib-jdk8")

    // bnodes API（仅编译期，运行时由 bnodes 插件提供）
    compileOnly(files("lib/bnodes.jar"))

    // Paper 26.x API
    compileOnly("io.papermc.paper:paper-api:26.1.2.build.74-stable")

    // squaremap API（可选依赖，运行时由 squaremap 插件提供）
    compileOnly("xyz.jpenilla:squaremap-api:1.3.16-SNAPSHOT")

    // 测试
    testImplementation("org.jetbrains.kotlin:kotlin-test")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit")
}

tasks.withType<KotlinCompile> {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_25)
    }
}

tasks {
    processResources {
        val props = mapOf(
            "version" to project.version,
        )
        inputs.properties(props)
        filesMatching("plugin.yml") {
            expand(props)
        }
    }

    build {
        dependsOn(shadowJar)
    }

    test {
        testLogging.showStandardStreams = true
    }

    shadowJar {
        archiveBaseName.set("bports")
        archiveClassifier.set("")
    }
}

// 普通 jar 加 plain 后缀，避免与 shadowJar 输出重名
tasks.named<Jar>("jar") {
    archiveClassifier.set("plain")
}
