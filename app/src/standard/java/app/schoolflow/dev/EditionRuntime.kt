package app.schoolflow.dev

/**
 * Standard Edition runtime binding (Section 16).
 * Intentionally contains ZERO Developer Account Manager, Developer Tools, environment switching,
 * fault simulation, or tier override code so Standard APKs never package developer internals.
 */
object EditionRuntime : EditionFeatureSet {
    override val isDeveloperEdition: Boolean = false
}
