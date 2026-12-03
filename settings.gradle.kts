import java.util.Properties

pluginManagement {
	repositories {
		google {
			content {
				includeGroupByRegex("com\\.android.*")
				includeGroupByRegex("com\\.google.*")
				includeGroupByRegex("androidx.*")
			}
		}
		mavenCentral()
		gradlePluginPortal()
	}
}
dependencyResolutionManagement {
	repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
	repositories {
		google()
		mavenCentral()
		maven { setUrl("https://jitpack.io") }
	}
}

rootProject.name = "LapisBt"
include(":app")
include(":lapisbt")
include(":lapisbt-logger")
include(":lapisbt-testing")
include(":lapisbt-rpc")
include(":lapisbt-rpc-testing")
include(":lapisbt-rpc-benchmarks")

val adbPeerLinkCheckout = providers.gradleProperty("adbPeerLinkCheckout").orElse(
	providers.fileContents(layout.settingsDirectory.file("local.properties")).asText.map { contents ->
		Properties().apply { load(contents.reader()) }.getProperty("adbPeerLinkCheckout", "")
	},
)

adbPeerLinkCheckout.orNull?.takeIf { it.isNotBlank() }?.let { checkout ->
	includeBuild(checkout) {
		dependencySubstitution {
			substitute(module("com.github.ElianFabian.AdbPeerLink:adbpeerlink")).using(project(":adbpeerlink"))
		}
	}
}

if (!adbPeerLinkCheckout.orNull.isNullOrBlank() ||
	providers.gradleProperty("lapisbtAdb").orNull.toBoolean() ||
	providers.gradleProperty("lapisbtAdbSample").orNull.toBoolean()
) {
	include(":lapisbt-adb", ":lapisbt-adb-testing")
}
