import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
	alias(libs.plugins.androidLibrary)
}

android {
	namespace = "com.elianfabian.lapisbt.extensions"
	compileSdk = 36

	defaultConfig {
		minSdk = libs.versions.lapisMinSdk.get().toInt()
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
	api(libs.activityResultBridge)
	implementation(libs.activityProvider)
	implementation(libs.androidx.activity)
	implementation(libs.androidx.lifecycleRuntimeKtx)
	implementation(libs.kotlinxCoroutinesAndroid)
	testImplementation(libs.junit)
	testImplementation(libs.kotlinxCoroutinesTest)
}
