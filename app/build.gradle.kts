plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.protobuf")
}

android {
    namespace = "vn.bui.watch5active"
    compileSdk = 34

    defaultConfig {
        applicationId = "vn.bui.watch5active"
        minSdk = 26
        targetSdk = 34
        versionCode = 13
        versionName = "0.3.4"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
    }

    // Kotlin 2.0: Compose Compiler là Gradle plugin riêng (khai ở trên),
    // không dùng composeOptions.kotlinCompilerExtensionVersion nữa.
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:3.25.3"
    }
    generateProtoTasks {
        all().forEach { task ->
            task.builtins {
                // Kotlin DSL: dùng create(), không phải id() — id() chỉ có trong Groovy DSL
                create("java")
            }
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.compose.ui:ui:1.7.2")
    implementation("androidx.compose.ui:ui-tooling-preview:1.7.2")
    implementation("androidx.compose.material3:material3:1.3.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.5")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.5")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    // Đọc thư mục log qua SAF (DocumentFile) để tự tìm auth key
    implementation("androidx.documentfile:documentfile:1.0.1")

    // Protobuf runtime for xiaomi.proto (Command/Auth/System/Health/...)
    // Full protobuf-java (not javalite): Gadgetbridge's generated XiaomiProto
    // uses the full API, and the `java` builtin above generates full code.
    implementation("com.google.protobuf:protobuf-java:3.25.3")
    testImplementation("junit:junit:4.13.2")
    // AES-CCM (auth V1) — same engine Gadgetbridge uses via BouncyCastle
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")

    debugImplementation("androidx.compose.ui:ui-tooling:1.7.2")
}
