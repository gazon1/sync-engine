plugins {
    alias(libs.plugins.dokka)
}

dependencies {
    dokka(project(":sync-contract"))
    dokka(project(":sync-engine"))
    dokka(project(":sync-testkit"))
}

dokka {
    moduleName.set("Sync Engine")
    dokkaPublications.html {
        outputDirectory = layout.projectDirectory.dir("public/apidocs")
    }
}
