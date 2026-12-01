plugins { alias(libs.plugins.agp.lib) }

android {
    namespace = "org.aevix.dex2oat"

    defaultConfig { minSdk = 29 }

    androidResources { enable = false }

    externalNativeBuild { cmake { path("src/main/cpp/CMakeLists.txt") } }
}
