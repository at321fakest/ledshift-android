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
		versionCode = 100
		versionName = "0.5.92"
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

// the installer tests run on the computer, without a phone
dependencies {
	testImplementation("junit:junit:4.13.2")
	testImplementation("org.json:json:20240303")
}
