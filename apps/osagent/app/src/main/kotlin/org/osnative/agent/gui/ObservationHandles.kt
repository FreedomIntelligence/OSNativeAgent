package org.osnative.agent.gui

/** Reuse a handle only when the entire freshly read locator is unchanged.
 * The cache contains the previous snapshot, not Android node objects.
 */
internal class ObservationHandles<Key>(private val allocate: () -> String) {
    private var previous: Map<Key, String> = emptyMap()
    private var current = LinkedHashMap<Key, String>()

    fun beginSnapshot() { current = LinkedHashMap() }

    fun handleFor(locator: Key): String = current.getOrPut(locator) {
        previous[locator] ?: allocate()
    }

    fun finishSnapshot() {
        previous = current
        current = LinkedHashMap()
    }
}
