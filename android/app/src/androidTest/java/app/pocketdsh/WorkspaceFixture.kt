package app.pocketdsh

/** Seed fixtures and simulate edits from outside the application. Production
 * mutations pass through WorkspaceTransaction. */
internal fun WorkspaceFiles.writeText(storage: WorkspaceStorage, path: String, text: String) {
    val bytes = textBytes(text)
    storage.write(path) { it.write(bytes) }
}
