plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
    id("maven-publish")
}

/*
 * The video controls and gestures every app shares, and playing on a TV through Google Cast or AirPlay.
 * It has no video engine of its own: an app hands it a VideoHandle, whatever it plays with.
 */
android {
    namespace = "io.github.shoalapps.common.player"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
    }
    packaging {
        resources.excludes += "/META-INF/versions/9/OSGI-INF/MANIFEST.MF"
    }
    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    api(project(":expressive"))
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core:1.19.1")
    // AirPlay's pairing. Android has these only from version 13; R8 keeps just the few classes used.
    implementation("org.bouncycastle:bcprov-jdk18on:1.84")
    // Only for Media3Handle: an app that plays with something else doesn't carry it.
    compileOnly("androidx.media3:media3-common:1.11.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

publishing {
    repositories {
        maven {
            name = "Pages"
            url = uri(rootProject.layout.buildDirectory.dir("repo"))
        }
    }
    publications {
        register<MavenPublication>("release") {
            artifactId = "shoal-player"
            afterEvaluate {
                from(components["release"])
            }
            pom {
                name = "Cuttle Apps Player"
                description = "Video controls, gestures and casting shared by Cuttle Apps"
                url = "https://github.com/CuttleApps/shoal-common"
                licenses {
                    license {
                        name = "GNU General Public License v3.0 or later"
                        url = "https://www.gnu.org/licenses/gpl-3.0.html"
                        distribution = "repo"
                    }
                }
            }
        }
    }
}
