plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.detekt)
}

val keystorePath: String? = System.getenv("KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
val keystorePassword: String? = System.getenv("KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
val keyAliasValue: String? = System.getenv("KEY_ALIAS")?.takeIf { it.isNotBlank() }
val keyPasswordValue: String? = System.getenv("KEY_PASSWORD")?.takeIf { it.isNotBlank() }
val hasReleaseSigning = keystorePath != null && keystorePassword != null &&
    keyAliasValue != null && keyPasswordValue != null

// Keystore de DEBUG versionado (android/keystore/debug.keystore, gerado
// uma vez pelo CI/manual; ver android/keystore/README.md): assinatura de
// debug estável entre máquinas/CI, para atualizar o APK sem desinstalar.
// Só é usado se o arquivo existir; sem ele, o build local usa o debug
// keystore padrão do AGP e não quebra. Nunca vale para release.
val debugKeystore = rootProject.file("keystore/debug.keystore")
val hasDebugKeystore = debugKeystore.exists()

android {
    namespace = "br.dev.painelmac"
    compileSdk = 36

    defaultConfig {
        applicationId = "br.dev.painelmac"
        minSdk = 26
        // target 36 (Android 16): edge-to-edge já era obrigatório no 35,
        // FGS dataSync e permissões já tratados; risco residual é de
        // comportamento em aparelho real (só o CI/device prova).
        targetSdk = 36
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = 4
        versionName = "1.3.0"
        // Fire HD pode ser 32 bits; sem x86.
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86_64")
        }
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    signingConfigs {
        if (hasDebugKeystore) {
            getByName("debug") {
                storeFile = debugKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(keystorePath.orEmpty())
                storePassword = keystorePassword
                keyAlias = keyAliasValue
                keyPassword = keyPasswordValue
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            isMinifyEnabled = false
            if (hasDebugKeystore) {
                signingConfig = signingConfigs.getByName("debug")
            }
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
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
    lint {
        abortOnError = true
        // Sem baseline: não há Java local para gerar um, e baseline
        // esconderia erro novo junto do antigo. Desabilita só checks
        // comprovadamente ruidosos para este projeto:
        // - GradleDependency/NewerVersionAvailable: quem propõe versão
        //   nova é o Dependabot (agrupado), não o lint de cada build.
        disable += listOf(
            "GradleDependency", "NewerVersionAvailable",
            // getString via LocalContext em callbacks/remember (não é
            // leitura durante a composição): a regra marca os 20 usos
            // legítimos; stringResource não serve fora de @Composable.
            "LocalContextGetResourceValueCall",
        )
    }
    testOptions {
        unitTests {
            all {
                // R7-2: casos compartilhados do filtro de segredos
                // (contracts/secret_cases.json na raiz do repo, fora
                // de android/). O teste unitário lê o arquivo direto
                // deste caminho; sem ele, o teste falha (não pula).
                systemProperty(
                    "painelmac.contractsDir",
                    rootProject.file("../contracts").absolutePath,
                )
            }
        }
    }
}

// Detekt conservador: config em android/config/detekt/detekt.yml
// (buildUponDefaultConfig, maxIssues 0 com regras ruidosas pré-existentes
// desligadas e documentadas lá). Só código main: nomes de teste em
// backticks e números mágicos de fixture não são o alvo.
// Compatibilidade: detekt 1.23.8 é a última 1.x; com Kotlin 2.2 ele roda
// sem type resolution na task `detekt` (regras que exigem binding são
// puladas). Se o CI mostrar incompatibilidade, é o detekt que sobe de
// versão, não o Kotlin que desce.
detekt {
    buildUponDefaultConfig = true
    allRules = false
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    source.setFrom(files("src/main/java"))
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.zxing.core)
    implementation(libs.androidx.glance.appwidget)
    implementation(libs.androidx.work.runtime.ktx)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.kotlinx.serialization.json)
}
