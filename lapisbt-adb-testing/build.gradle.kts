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
	testOptions {
		unitTests.isReturnDefaultValues = true
	}
}

dependencies {
	implementation(project(":lapisbt"))
	implementation("dev.adbpeerlink:adbpeerlink:0.2.0")
	implementation(libs.androidx.coreKtx)
	implementation(libs.kotlinxCoroutinesAndroid)
	testImplementation(libs.junit)
	testImplementation(libs.kotlinxCoroutinesTest)
}
