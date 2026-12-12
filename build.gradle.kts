import java.time.Duration
import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.4.21"
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.21"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

kotlin {
    // PhpStorm 2026.3 läuft auf JBR 25
    jvmToolchain(25)
    compilerOptions {
        // Keine DefaultImpls-Bridges für Plattform-Interfaces (vermeidet Verifier-Warnungen)
        jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.NO_COMPATIBILITY)
    }
}

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        val localPath = providers.gradleProperty("platformLocalPath").orNull
        if (!localPath.isNullOrBlank()) {
            local(localPath)
        } else {
            phpstorm(providers.gradleProperty("platformVersion"))
        }
        // Optionale Integrationen (im plugin.xml als optional deklariert)
        bundledPlugins("com.jetbrains.php", "com.intellij.platform.vcs", "Git4Idea")
        testFramework(TestFrameworkType.Platform)
    }
    // kotlinx-serialization, coroutines und org.jetbrains:markdown liefert die Plattform mit.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.opentest4j:opentest4j:1.3.0")
}

intellijPlatform {
    pluginConfiguration {
        name = providers.gradleProperty("pluginName")
        version = providers.gradleProperty("pluginVersion")
        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
            untilBuild = provider { null }
        }
    }
    // Interne Verteilung: keine Marketplace-Signatur nötig.
    buildSearchableOptions = false
    pluginVerification {
        ides {
            val localPath = providers.gradleProperty("platformLocalPath").orNull
            if (!localPath.isNullOrBlank()) local(file(localPath)) else recommended()
        }
    }
}

tasks {
    // Anzeigename enthält ein Leerzeichen; ZIP-Name bleibt URL-freundlich (OO-Assistant-<version>.zip).
    buildPlugin {
        archiveBaseName.set("OO-Assistant")
    }
    test {
        useJUnit()
        timeout.set(Duration.ofMinutes(10))
        // UI-Vorschau (ChatPreviewTest) braucht echte Fenster-Peers für Editor-Komponenten
        if (System.getenv("OO_UI_PREVIEW") != null) systemProperty("java.awt.headless", "false")
    }
}
