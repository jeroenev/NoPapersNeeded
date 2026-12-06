import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalog
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.kotlin.dsl.getByType

/**
 * The JDK, bytecode and Android SDK levels from the version catalog, for the convention plugins,
 * which get no type-safe `libs` accessor.
 */
class NpnBuildLevels private constructor(
    catalog: VersionCatalog,
) {
    /** The one JDK: runs Gradle, compiles every module and is the desktop app's runtime. */
    val jdk: Int = catalog.version("jdk").toInt()

    /** The bytecode level every module emits; Android shares it, so it stays below [jdk]. */
    val jvmTarget: String = catalog.version("jvm-target")

    private val compileSdkLevel = catalog.version("android-compileSdk").split('.')

    /** The Android API level compiled against; `37.1` in the catalog is API 37, minor level 1. */
    val compileSdk: Int = compileSdkLevel[0].toInt()

    /** The minor API level, which some libraries require (Compose 1.13 needs 37.1); null for none. */
    val compileSdkMinor: Int? = compileSdkLevel.getOrNull(1)?.toInt()

    val minSdk: Int = catalog.version("android-minSdk").toInt()

    /** Only apps and test apps have one; a library takes its app's. */
    val targetSdk: Int = catalog.version("android-targetSdk").toInt()

    companion object {
        fun of(project: Project): NpnBuildLevels =
            NpnBuildLevels(project.extensions.getByType<VersionCatalogsExtension>().named("libs"))

        private fun VersionCatalog.version(alias: String): String {
            val version = findVersion(alias).orElse(null) ?: error("No version '$alias' in the catalog")
            return version.requiredVersion
        }
    }
}
