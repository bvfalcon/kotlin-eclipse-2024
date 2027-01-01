package org.jetbrains.kotlin.aspects.navigation;

import org.aspectj.lang.annotation.SuppressAjWarnings;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.jdt.core.IJavaElement;
import org.eclipse.jdt.core.ITypeRoot;
import org.eclipse.jdt.internal.ui.text.java.hover.JavadocHover;
import org.eclipse.jdt.internal.ui.text.javadoc.JavadocContentAccess2;
import org.eclipse.jface.text.IRegion;
import org.jetbrains.kotlin.ui.editors.hover.KotlinElementDocumentation;

/** Shows KDoc in the Java editor in place of Javadoc, which compiled Kotlin classes don't have. */
@SuppressWarnings("restriction")
public aspect KotlinJavadocAspect {
    pointcut getContent(IJavaElement element) :
        args(element, boolean)
        && execution(String JavadocContentAccess2.getHTMLContent(IJavaElement, boolean));

    @SuppressAjWarnings({"adviceDidNotMatch"})
    String around(IJavaElement element) throws CoreException : getContent(element) {
        String result = proceed(element);
        return result != null ? result : KotlinElementDocumentation.getHtml(element);
    }

    pointcut addAnnotations(StringBuilder header) :
        args(header, ..)
        && execution(static void JavadocHover.addAnnotations(StringBuilder, IJavaElement, ITypeRoot, IRegion));

    @SuppressAjWarnings({"adviceDidNotMatch"})
    void around(StringBuilder header) : addAnnotations(header) {
        int start = header.length();
        proceed(header);
        KotlinElementDocumentation.removeMetadataAnnotation(header, start);
    }
}
