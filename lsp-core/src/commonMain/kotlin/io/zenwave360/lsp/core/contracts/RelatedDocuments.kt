package io.zenwave360.lsp.core.contracts

/**
 * Documents other than the one being answered for, as the server could obtain them: the editor's content when
 * they are open, otherwise what the server read. A document the server could not reach is simply absent.
 * [instead] has, for some of them, the one to use in their place: the ZDL of a project instead of another copy of the
 * same module (spec:flows/project-spec#ps-r5).
 */
class RelatedDocuments(private val documents: Map<String, DocumentSnapshot> = emptyMap(), private val instead: Map<String, String> = emptyMap()) {
    fun get(uri: String): DocumentSnapshot? = documents[uri]

    /** The one to use of [locations], in priority order: the first one there is (NAV-R9), or the one that goes instead of it. */
    fun winner(locations: List<String>): String? = locations.firstOrNull { get(it) != null }?.let { found -> instead[found]?.takeIf { get(it) != null } ?: found }

    val uris: Set<String> get() = documents.keys

    companion object {
        val NONE = RelatedDocuments()
    }
}
