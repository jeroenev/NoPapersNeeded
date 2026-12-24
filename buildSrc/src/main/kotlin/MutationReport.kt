import org.gradle.api.GradleException
import org.w3c.dom.Element
import org.xml.sax.SAXException
import java.io.File
import java.util.Locale
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** The detected and all mutants of a class, a package or a run. */
data class MutantCounts(
    val detected: Int,
    val total: Int,
) {
    operator fun plus(other: MutantCounts) = MutantCounts(detected + other.detected, total + other.total)

    /** Whether this score is lower than [other]'s, compared as exact fractions. */
    fun isBelow(other: MutantCounts): Boolean = detected.toLong() * other.total < other.detected.toLong() * total

    override fun toString(): String =
        if (total == 0) "-" else "%.1f%% (%d/%d)".format(Locale.ROOT, PERCENT * detected / total, detected, total)

    private companion object {
        const val PERCENT = 100.0
    }
}

/** A method by name, its overloads included, in one compiled class: a nested one is its own. */
data class MutatedMethod(
    val mutatedClass: String,
    val name: String,
)

/**
 * What a mutant changes, without where: line numbers and bytecode positions move whenever code above
 * them does. Several mutants of one method can share a site; their order tells them apart.
 */
data class MutantSite(
    val mutatedClass: String,
    val method: String,
    val methodDescription: String,
    val mutator: String,
    val description: String,
) {
    val mutatedMethod: MutatedMethod get() = MutatedMethod(mutatedClass, method)

    /** The class with its nested classes, lambdas and coroutines counted in. */
    val outerClass: String get() = outerClassOf(mutatedClass)
    val packageName: String get() = outerClass.substringBeforeLast('.', "")
}

/** Stops the build with [message] unless a report is what it should be. */
fun checkReport(
    holds: Boolean,
    message: () -> String,
) {
    if (!holds) throw GradleException(message())
}

fun outerClassOf(className: String): String = className.substringBefore('$')

/** One mutant within one version of the code: its site and its positions in the method's bytecode. */
data class MutantId(
    val site: MutantSite,
    val indexes: List<Int>,
)

/** What one run saw a mutant do. A crash or a memory error is a kill, as PIT counts it. */
enum class Outcome { KILLED, TIMED_OUT, MISSED }

data class Mutant(
    val id: MutantId,
    val line: Int,
    val outcome: Outcome,
    /** The tests PIT ran against it, which is most of what it cost; PIT writes 0 for a timeout. */
    val testsRun: Int,
)

/** One PIT run's `mutations.xml`. */
class MutationReport(
    val mutants: List<Mutant>,
) {
    val byOuterClass: Map<String, List<Mutant>> by lazy { mutants.groupBy { it.id.site.outerClass } }

    companion object {
        /** Reads [file], refusing one that is missing, empty or cut short: PIT writes it only at the end. */
        fun read(file: File): MutationReport {
            checkReport(file.isFile) { "No mutation report at $file" }
            val factory =
                DocumentBuilderFactory.newInstance().apply {
                    setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                    setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                }
            val builder = factory.newDocumentBuilder().apply { setErrorHandler(null) }
            val root =
                try {
                    builder.parse(file).documentElement
                } catch (e: SAXException) {
                    throw GradleException("$file is not a complete mutation report: ${e.message}", e)
                }
            checkReport(root.tagName == "mutations") { "$file is not a mutation report" }
            val mutants = root.children("mutation").map(::mutant)
            val repeated =
                mutants
                    .groupingBy { it.id }
                    .eachCount()
                    .entries
                    .firstOrNull { it.value > 1 }
            checkReport(repeated == null) { "$file has a mutant twice: ${repeated?.key}" }
            return MutationReport(mutants)
        }

        private fun mutant(element: Element): Mutant {
            fun text(tag: String) =
                element
                    .children(tag)
                    .firstOrNull()
                    ?.textContent
                    ?.trim()
                    .orEmpty()
            val site =
                MutantSite(
                    mutatedClass = text("mutatedClass"),
                    method = text("mutatedMethod"),
                    methodDescription = text("methodDescription"),
                    mutator = text("mutator").substringAfterLast('.'),
                    description = text("description"),
                )
            val indexes =
                element
                    .children("indexes")
                    .flatMap { it.children("index") }
                    .map { it.textContent.trim().toInt() }
            val outcome =
                when {
                    element.getAttribute("status") == "TIMED_OUT" -> Outcome.TIMED_OUT
                    element.getAttribute("detected").toBoolean() -> Outcome.KILLED
                    else -> Outcome.MISSED
                }
            return Mutant(
                id = MutantId(site, indexes),
                line = text("lineNumber").toInt(),
                outcome = outcome,
                testsRun = element.getAttribute("numberOfTestsRun").toInt(),
            )
        }

        private fun Element.children(tag: String): List<Element> =
            generateSequence(
                firstChild,
            ) { it.nextSibling }.filterIsInstance<Element>().filter { it.tagName == tag }.toList()
    }
}
