import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
	alias(libs.plugins.androidApplication)
}

android {
	namespace = "com.elianfabian.lapisbt.adb.testing"
	compileSdk = 36

	defaultConfig {
		applicationId = "com.elianfabian.lapisbt.adb.testing"
		minSdk = 26
		targetSdk = 36
	}

	sourceSets.named("main") {
		kotlin.directories += rootProject.file("testing-support/src/main/kotlin").path
	}

	compileOptions {
		sourceCompatibility = JavaVersion.VERSION_11
		targetCompatibility = JavaVersion.VERSION_11
	}
	kotlin {
		compilerOptions {
			jvmTarget = JvmTarget.JVM_11
		}
	}
}

dependencies {
	implementation(project(":lapisbt-adb"))
	implementation(project(":lapisbt-rpc"))
	implementation(libs.androidx.coreKtx)
	implementation(libs.kotlinxCoroutinesAndroid)
}
