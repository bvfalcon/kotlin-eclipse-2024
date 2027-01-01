package org.jetbrains.kotlin.ui.editors.codeassist;

import org.eclipse.swt.graphics.Point;

/**
 * SWT {@link Point} is a sealed class with a public constructor. The Kotlin
 * compiler (language version 1.9) does not allow calling it, so Java does.
 */
final class SwtPoints {
	private SwtPoints() {
	}

	static Point point(int x, int y) {
		return new Point(x, y);
	}
}
