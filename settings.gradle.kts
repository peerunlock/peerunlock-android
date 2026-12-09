pluginManagement {
    repositories {
        // The development shell and jail can resolve directly from the same
        // fixed-output artifacts that Nixpkgs replays during package builds.
        val cache = providers.environmentVariable("PEERUNLOCK_MAVEN_CACHE").orNull
        google {
            if (cache != null) url = uri("$cache/https/dl.google.com/dl/android/maven2")
        }
        mavenCentral {
            if (cache != null) url = uri("$cache/https/repo.maven.apache.org/maven2")
        }
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories.addAll(pluginManagement.repositories)
}
rootProject.name = "peerunlock-android"
