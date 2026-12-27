plugins {
	id("com.android.application")
	id("org.jetbrains.kotlin.android")
}

android {
	namespace = "app.ledshift"
	compileSdk = 35

	defaultConfig {
		applicationId = "app.ledshift"
		minSdk = 26
		targetSdk = 35
		versionCode = 43
		versionName = "0.5.27"
	}

	buildTypes {
		release {
			isMinifyEnabled = false
			// Sideloaded personal build: signed with the local debug key so updates install over each other.
			signingConfig = signingConfigs.getByName("debug")
		}
	}

	compileOptions {
		sourceCompatibility = JavaVersion.VERSION_17
		targetCompatibility = JavaVersion.VERSION_17
	}
	kotlinOptions {
		jvmTarget = "17"
	}
}
