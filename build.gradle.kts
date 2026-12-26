// Top-level build file. Plugins werden hier nur deklariert (apply false) und in
// den Modulen angewandt.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.ksp) apply false
}
