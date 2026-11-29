import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters

/**
 * Limits how many type-resolved detekt tasks run at once. Each one runs inside the Gradle daemon
 * with its own Kotlin Analysis API session over a whole compilation's classpath; npn.detekt sets the
 * limit, so `detektTyped` no longer fills the daemon's heap with all of them together.
 */
abstract class TypedDetektLimit : BuildService<BuildServiceParameters.None>
