package org.jetbrains.kotlin.ui.refactorings.rename

import org.eclipse.core.resources.IFile
import org.eclipse.core.resources.IResource
import org.eclipse.core.runtime.IAdaptable
import org.eclipse.jface.action.Action
import org.eclipse.jface.action.ActionContributionItem
import org.eclipse.jface.action.IContributionItem
import org.eclipse.jface.dialogs.IInputValidator
import org.eclipse.jface.dialogs.InputDialog
import org.eclipse.jface.viewers.IStructuredSelection
import org.eclipse.jface.window.Window
import org.eclipse.ui.PlatformUI
import org.eclipse.ui.actions.CompoundContributionItem
import org.eclipse.ui.handlers.IHandlerService
import org.jetbrains.kotlin.core.builder.KotlinPsiManager
import org.jetbrains.kotlin.core.log.KotlinLogger
import org.jetbrains.kotlin.psi.KtClassOrObject

private const val RENAME_RESOURCE_COMMAND = "org.eclipse.ltk.ui.refactoring.commands.renameResource"

/**
 * The Refactor menu of a Kotlin file in the explorers: Rename renames the class of the file, Rename File only the
 * file itself.
 */
class KotlinExplorerRefactorItems : CompoundContributionItem() {
    override fun getContributionItems(): Array<IContributionItem> {
        val window = PlatformUI.getWorkbench().activeWorkbenchWindow ?: return emptyArray()
        val selected = (window.selectionService.selection as? IStructuredSelection)?.firstElement
        val file = selected as? IFile
            ?: (selected as? IAdaptable)?.getAdapter(IFile::class.java)
            ?: return emptyArray()

        val renameClass = mainClass(file)?.let { declaration ->
            action("Rename...") { renameClass(file, declaration) }
        }
        val renameFile = action("Rename File...") {
            window.getService(IHandlerService::class.java).executeCommand(RENAME_RESOURCE_COMMAND, null)
        }

        return listOfNotNull(renameClass, renameFile).toTypedArray()
    }

    private fun action(text: String, run: () -> Unit): IContributionItem =
        ActionContributionItem(object : Action(text) {
            override fun run() {
                try {
                    run.invoke()
                } catch (e: Exception) {
                    KotlinLogger.logError(e)
                }
            }
        })

    // The class named as the file, or the only one the file has
    private fun mainClass(file: IFile): KtClassOrObject? {
        if (!file.exists() || !KotlinPsiManager.existsSourceFile(file)) return null

        val classes = KotlinPsiManager.getParsedFile(file).declarations
            .filterIsInstance<KtClassOrObject>()
            .filter { it.name != null }

        return classes.find { it.name == file.fullPath.removeFileExtension().lastSegment() } ?: classes.singleOrNull()
    }

    private fun renameClass(file: IFile, declaration: KtClassOrObject) {
        val window = PlatformUI.getWorkbench().activeWorkbenchWindow
        val oldName = declaration.name ?: return

        val validator = IInputValidator { name ->
            when {
                name == oldName -> ""
                !name.matches(Regex("[\\p{L}_][\\p{L}\\p{N}_]*")) -> "Not a valid class name"
                else -> null
            }
        }
        val dialog = InputDialog(window.shell, "Rename Class", "New name:", oldName, validator)
        if (dialog.open() != Window.OK) return
        val newName = dialog.value

        performRename(KotlinClassRenameProcessor(declaration, newName), window)
    }
}
