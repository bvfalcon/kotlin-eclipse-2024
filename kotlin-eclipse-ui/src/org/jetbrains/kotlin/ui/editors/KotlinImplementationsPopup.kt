package org.jetbrains.kotlin.ui.editors

import org.eclipse.jdt.core.IJavaElement
import org.eclipse.jdt.core.IMethod
import org.eclipse.jdt.core.IType
import org.eclipse.jdt.ui.JavaElementLabelProvider
import org.eclipse.jface.dialogs.PopupDialog
import org.eclipse.jface.text.IRegion
import org.eclipse.jface.text.ITextViewerExtension5
import org.eclipse.jface.viewers.DelegatingStyledCellLabelProvider
import org.eclipse.jface.viewers.ITreeContentProvider
import org.eclipse.jface.viewers.StructuredSelection
import org.eclipse.jface.viewers.StyledString
import org.eclipse.jface.viewers.TreeViewer
import org.eclipse.jface.viewers.Viewer
import org.eclipse.jface.viewers.ViewerFilter
import org.eclipse.swt.SWT
import org.eclipse.swt.custom.StyledText
import org.eclipse.swt.events.SelectionListener
import org.eclipse.swt.graphics.Image
import org.eclipse.swt.graphics.Point
import org.eclipse.swt.layout.GridData
import org.eclipse.swt.widgets.Label
import org.eclipse.swt.widgets.Event
import org.eclipse.swt.widgets.Composite
import org.eclipse.swt.widgets.Control
import org.eclipse.swt.widgets.Text

/**
 * Looks like the popup of the Java editor with implementations: a filter and a tree of classes under the one they
 * implement. That popup can't be used itself, because it searches on its own and can miss Kotlin classes.
 *
 * @param base the implemented class or method
 * @param isMethod types which only inherit the method are grayed out, and kept only above ones declaring it
 */
internal class KotlinImplementationsPopup(
    private val textWidget: StyledText,
    private val viewer: Any,
    private val region: IRegion,
    private val base: IJavaElement,
    subtypes: List<Subtype>,
    private val isMethod: Boolean,
    private val open: (IJavaElement) -> Unit
) : PopupDialog(
    textWidget.shell, INFOPOPUPRESIZE_SHELLSTYLE, true, false, false, false, false, title(base), null
) {
    private lateinit var filterText: Text
    private lateinit var tree: TreeViewer

    private val root = buildTree(subtypes)

    private class Node(val type: IType, val member: IMethod?, val isDeclaring: Boolean) {
        var parent: Node? = null
        val children = arrayListOf<Node>()
    }

    private fun buildTree(subtypes: List<Subtype>): Node {
        val baseType = typeOf(base)
        val root = Node(baseType, base as? IMethod, true)
        val nodes = subtypes.associate { it.name to Node(it.type, it.member, !isMethod || it.member != null) }

        for (subtype in subtypes) {
            val node = nodes.getValue(subtype.name)
            val parents = subtype.supertypes.mapNotNull { nodes[it] }.filter { it !== node }
            // As in the Java editor, a class is shown under its superclass rather than under an interface
            node.parent = parents.firstOrNull { !it.type.isInterface } ?: parents.firstOrNull() ?: root
            node.parent!!.children.add(node)
        }
        sortAndPrune(root)

        return root
    }

    // Classes go before interfaces, branches without the method are removed
    private fun sortAndPrune(node: Node) {
        node.children.forEach(::sortAndPrune)
        node.children.removeAll { !it.isDeclaring && it.children.isEmpty() }
        node.children.sortWith(compareBy<Node> { it.type.isInterface }.thenBy { it.type.elementName })
    }

    override fun createTitleControl(parent: Composite): Control {
        val title = super.createTitleControl(parent)
        (title.layoutData as? GridData)?.grabExcessHorizontalSpace = true
        return title
    }

    override fun createDialogArea(parent: Composite): Control {
        val area = super.createDialogArea(parent) as Composite

        filterText = Text(area, SWT.NONE)
        filterText.layoutData = GridData(SWT.FILL, SWT.TOP, true, false)

        Label(area, SWT.SEPARATOR or SWT.HORIZONTAL).layoutData = GridData(SWT.FILL, SWT.TOP, true, false)

        tree = TreeViewer(area, SWT.SINGLE or SWT.V_SCROLL or SWT.H_SCROLL)
        tree.control.layoutData = GridData(SWT.FILL, SWT.FILL, true, true).apply {
            widthHint = 480
            heightHint = 240
        }
        tree.contentProvider = object : ITreeContentProvider {
            override fun getElements(input: Any?): Array<Any> = arrayOf(root)
            override fun getChildren(parent: Any): Array<Any> = (parent as Node).children.toTypedArray()
            override fun getParent(element: Any): Any? = (element as Node).parent
            override fun hasChildren(element: Any): Boolean = (element as Node).children.isNotEmpty()
        }
        tree.labelProvider = DelegatingStyledCellLabelProvider(Labels())
        tree.addFilter(object : ViewerFilter() {
            override fun select(viewer: Viewer?, parent: Any?, element: Any): Boolean =
                filterText.text.isBlank() || firstMatch(element as Node) != null
        })
        // The input must differ from the elements, otherwise the tree shows the base class inside of itself
        tree.input = subtypesMarker
        tree.expandAll()
        selectFirstMatch()

        filterText.addModifyListener {
            tree.refresh()
            tree.expandAll()
            selectFirstMatch()
        }
        filterText.addListener(SWT.KeyDown) { event ->
            when (event.keyCode) {
                SWT.ARROW_DOWN, SWT.ARROW_UP -> {
                    tree.control.setFocus()
                    event.doit = false
                }
                SWT.CR.code, SWT.KEYPAD_CR -> openSelected()
            }
        }
        tree.tree.addSelectionListener(SelectionListener.widgetDefaultSelectedAdapter { openSelected() })
        // As in the Java editor, the class under the mouse is selected and one click opens it
        fun itemAt(event: Event) =
            tree.tree.run { getItem(toControl(toDisplay(event.x, event.y))) }

        tree.tree.addListener(SWT.MouseMove) { event ->
            val item = itemAt(event)
            if (item != null && item !in tree.tree.selection) {
                tree.tree.setSelection(item)
            }
        }
        tree.tree.addListener(SWT.MouseUp) { event ->
            if (event.button == 1 && itemAt(event) != null) openSelected()
        }

        return area
    }

    override fun getFocusControl(): Control = filterText

    // Under the name the implementations are asked for
    override fun getInitialLocation(initialSize: Point): Point {
        val offset = (viewer as? ITextViewerExtension5)?.modelOffset2WidgetOffset(region.offset) ?: region.offset
        val location = textWidget.getLocationAtOffset(offset.coerceIn(0, textWidget.charCount))
        return textWidget.toDisplay(location.x, location.y + textWidget.lineHeight)
    }

    // The node itself or one below it whose name contains the text of the filter
    private fun firstMatch(node: Node): Node? =
        node.takeIf { it.type.elementName.contains(filterText.text.trim(), ignoreCase = true) }
            ?: node.children.firstNotNullOfOrNull(::firstMatch)

    private fun selectFirstMatch() {
        val match = if (filterText.text.isBlank()) root.children.firstOrNull() else firstMatch(root)
        // Without a filter the tree stays at its top, where the implemented class is shown
        match?.let { tree.setSelection(StructuredSelection(it), filterText.text.isNotBlank()) }
        if (filterText.text.isBlank()) tree.tree.items.firstOrNull()?.let { tree.tree.topItem = it }
    }

    private fun openSelected() {
        val selected = tree.structuredSelection.firstElement as? Node ?: return
        close()
        open(selected.member ?: selected.type)
    }

    private class Labels : DelegatingStyledCellLabelProvider.IStyledLabelProvider,
        org.eclipse.jface.viewers.LabelProvider() {
        // Overlays mark abstract and final classes, as the Java editor does
        private val images = JavaElementLabelProvider(
            JavaElementLabelProvider.SHOW_SMALL_ICONS or JavaElementLabelProvider.SHOW_OVERLAY_ICONS
        )

        // Classes are shown for methods too, with the names before the packages
        override fun getStyledText(element: Any): StyledString {
            val node = element as Node
            val name = node.type.getTypeQualifiedName('.')
            val packageName = node.type.packageFragment.elementName
            val label = if (node.isDeclaring) StyledString(name) else StyledString(name, StyledString.QUALIFIER_STYLER)

            return label.append(if (packageName.isEmpty()) "" else " - $packageName", StyledString.QUALIFIER_STYLER)
        }

        override fun getImage(element: Any): Image? = images.getImage((element as Node).type)

        override fun dispose() {
            images.dispose()
            super.dispose()
        }
    }

    private companion object {
        val subtypesMarker = Any()

        fun typeOf(element: IJavaElement): IType = if (element is IMethod) element.declaringType else element as IType

        fun title(base: IJavaElement): String {
            val name = typeOf(base).elementName + if (base is IMethod) ".${base.elementName}()" else ""
            return "Types implementing or defining '$name'"
        }
    }
}
