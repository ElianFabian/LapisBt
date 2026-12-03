import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
	alias(libs.plugins.androidLibrary)
}

android {
	namespace = "com.elianfabian.lapisbt.adb"
	compileSdk = 36
	defaultConfig {
		minSdk = 26
	}
	compileOptions {
		sourceCompatibility = JavaVersion.VERSION_11
		targetCompatibility = JavaVersion.VERSION_11
	}
	kotlin {
		explicitApi()
		compilerOptions {
			jvmTarget = JvmTarget.JVM_11
		}
	}
	testOptions {
		unitTests.isReturnDefaultValues = true
	}
}

dependencies {
	api(project(":lapisbt"))
	api("com.github.ElianFabian.AdbPeerLink:adbpeerlink:0.3.0")
	api(libs.kotlinxCoroutinesCore)
	implementation(libs.androidx.annotationJvm)
	implementation(libs.kotlinxCoroutinesAndroid)
	testImplementation(libs.junit)
	testImplementation(libs.kotlinxCoroutinesTest)
}
