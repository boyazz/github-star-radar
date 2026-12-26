import java.security.SecureRandom
import java.util.Properties
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val appVersionCode = 12
val appVersionName = "1.8.0"

val endpointsGenDir = layout.buildDirectory.dir("generated/source/endpoints")

val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

val secretsProps = Properties().apply {
    val f = rootProject.file("secrets.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "top.boya.starradar"
    compileSdk = 35

    defaultConfig {
        applicationId = "top.boya.starradar"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
    }

    signingConfigs {
        create("release") {
            val storeFilePath = keystoreProps.getProperty("storeFile")
            if (!storeFilePath.isNullOrBlank()) {
                storeFile = rootProject.file(storeFilePath)
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            val relSigning = signingConfigs.findByName("release")
            if (relSigning?.storeFile != null) {
                signingConfig = relSigning
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    sourceSets {
        getByName("main") {
            java.srcDir(endpointsGenDir)
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
}

val generateEncryptedEndpoints by tasks.registering {
    val outDir = endpointsGenDir
    outputs.dir(outDir)
    outputs.upToDateWhen { false }
    doLast {
        val rng = SecureRandom()
        val keyBytes = ByteArray(32).also { rng.nextBytes(it) }
        val maskBytes = ByteArray(32).also { rng.nextBytes(it) }
        val maskedKey = ByteArray(32) { i -> (keyBytes[i].toInt() xor maskBytes[i].toInt()).toByte() }
        val keySpec = SecretKeySpec(keyBytes, "AES")

        fun enc(plain: String): String {
            val iv = ByteArray(12).also { rng.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(128, iv))
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val blob = ByteArray(iv.size + ct.size)
            System.arraycopy(iv, 0, blob, 0, iv.size)
            System.arraycopy(ct, 0, blob, iv.size, ct.size)
            return blob.joinToString(",") { "${it.toInt()}" }
        }

        fun toByteArrayLiteral(bytes: ByteArray): String =
            bytes.joinToString(",") { "${it.toInt()}" }

        val h2 = "https" + "://"
        val baseUrl = (secretsProps.getProperty("RADAR_BASE_URL") ?: System.getenv("RADAR_BASE_URL") ?: "")
            .trim()
            .trimEnd('/')
        val apiKey = (secretsProps.getProperty("RADAR_API_KEY") ?: System.getenv("RADAR_API_KEY") ?: "").trim()
        val owner = (secretsProps.getProperty("OTA_OWNER") ?: "boyazz").trim()
        val repo = (secretsProps.getProperty("OTA_REPO") ?: "github-star-radar").trim()
        val promoUrl = (secretsProps.getProperty("PROMO_DOWNLOAD_URL") ?: "").trim()

        val manifestUrls = listOf(
            "${h2}gitee.com/$owner/$repo/raw/main/ota/latest.json",
            "${h2}raw.gitcode.com/$owner/$repo/raw/main/ota/latest.json",
            "${h2}raw.githubusercontent.com/$owner/$repo/main/ota/latest.json",
            "${h2}ghfast.top/${h2}raw.githubusercontent.com/$owner/$repo/main/ota/latest.json"
        )
        val downloadTemplates = listOf(
            "${h2}gitee.com/$owner/$repo/releases/download/{tag}/{file}",
            "${h2}gitcode.com/$owner/$repo/releases/download/{tag}/{file}",
            "${h2}github.com/$owner/$repo/releases/download/{tag}/{file}",
            "${h2}ghfast.top/${h2}github.com/$owner/$repo/releases/download/{tag}/{file}"
        )

        val targetFile = outDir.get().file("top/boya/starradar/security/EndpointVault.kt").asFile
        targetFile.parentFile.mkdirs()
        targetFile.writeText(
            """
            package top.boya.starradar.security

            import javax.crypto.Cipher
            import javax.crypto.spec.GCMParameterSpec
            import javax.crypto.spec.SecretKeySpec

            internal object EndpointVault {
                private val kA = byteArrayOf(${toByteArrayLiteral(maskedKey)})
                private val kB = byteArrayOf(${toByteArrayLiteral(maskBytes)})

                private val keySpec: SecretKeySpec by lazy {
                    val raw = ByteArray(kA.size) { i -> (kA[i].toInt() xor kB[i].toInt()).toByte() }
                    SecretKeySpec(raw, "AES")
                }

                private fun dec(blob: ByteArray): String {
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(128, blob, 0, 12))
                    return String(cipher.doFinal(blob, 12, blob.size - 12), Charsets.UTF_8)
                }

                val apiBaseUrl: String by lazy { dec(byteArrayOf(${enc(baseUrl)})) }
                val apiKey: String by lazy { dec(byteArrayOf(${enc(apiKey)})) }
                val promoDownloadUrl: String by lazy { dec(byteArrayOf(${enc(promoUrl)})) }

                val pathHealth: String by lazy { dec(byteArrayOf(${enc("/api/health")})) }
                val pathDaily: String by lazy { dec(byteArrayOf(${enc("/api/daily")})) }
                val pathDates: String by lazy { dec(byteArrayOf(${enc("/api/dates")})) }
                val pathLatestSummary: String by lazy { dec(byteArrayOf(${enc("/api/latest-summary")})) }
                val pathRefresh: String by lazy { dec(byteArrayOf(${enc("/api/refresh")})) }
                val pathTranslate: String by lazy { dec(byteArrayOf(${enc("/api/translate")})) }
                val pathReadme: String by lazy { dec(byteArrayOf(${enc("/api/readme")})) }
                val pathSearch: String by lazy { dec(byteArrayOf(${enc("/api/search")})) }
                val pathFavorites: String by lazy { dec(byteArrayOf(${enc("/api/favorites")})) }
                val pathHistory: String by lazy { dec(byteArrayOf(${enc("/api/history")})) }
                val pathReleases: String by lazy { dec(byteArrayOf(${enc("/api/releases")})) }

                val otaManifestUrls: List<String> by lazy {
                    listOf(
                        ${manifestUrls.joinToString(",\n                        ") { "dec(byteArrayOf(${enc(it)}))" }}
                    )
                }

                private val otaDownloadTemplates: List<String> by lazy {
                    listOf(
                        ${downloadTemplates.joinToString(",\n                        ") { "dec(byteArrayOf(${enc(it)}))" }}
                    )
                }

                fun otaApkDownloadUrls(tag: String, fileName: String): List<String> =
                    otaDownloadTemplates.map { it.replace("{tag}", tag).replace("{file}", fileName) }
            }
            """.trimIndent(),
            Charsets.UTF_8
        )
    }
}

val archiveVersionedReleaseApk by tasks.registering(Copy::class) {
    from(layout.buildDirectory.file("outputs/apk/release/app-release.apk"))
    into(rootProject.layout.projectDirectory.dir("../releases"))
    rename { "GitHubStarRadar-v$appVersionName.apk" }
}

tasks.configureEach {
    if (name == "preBuild" || (name.startsWith("compile") && name.endsWith("Kotlin"))) {
        dependsOn(generateEncryptedEndpoints)
    }
    if (name == "assembleRelease") {
        finalizedBy(archiveVersionedReleaseApk)
    }
}
