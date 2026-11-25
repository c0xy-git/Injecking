package io.injacking.ui;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.text.BadLocationException;
import java.awt.*;
import java.awt.event.HierarchyEvent;
import java.awt.geom.Rectangle2D;

final class CodeView extends JPanel {
    private final JTextArea code = new JTextArea();
    private final JTextArea numbers = new JTextArea();
    private final JScrollPane scroll = new JScrollPane(code);
    private int highlightedLine = -1;

    CodeView(String heading, Color background, Color headingBackground, Color headingForeground) {
        super(new BorderLayout());
        setBackground(Color.WHITE);
        setBorder(BorderFactory.createLineBorder(Theme.LINE));
        JLabel title = Theme.label(heading, 12, headingForeground);
        title.setFont(Theme.font(Font.BOLD, 12));
        title.setOpaque(true);
        title.setBackground(headingBackground);
        title.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.LINE), new EmptyBorder(10, 12, 10, 12)));
        add(title, BorderLayout.NORTH);
        code.setEditable(false);
        code.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));
        code.setForeground(Theme.INK);
        code.setBackground(background);
        code.setTabSize(4);
        code.setBorder(new EmptyBorder(12, 10, 12, 14));
        code.setLineWrap(false);
        numbers.setEditable(false);
        numbers.setFocusable(false);
        numbers.setFont(code.getFont());
        numbers.setForeground(Theme.MUTED);
        numbers.setBackground(Theme.SOFT);
        numbers.setBorder(new EmptyBorder(12, 8, 12, 8));
        Theme.scrollPane(scroll);
        scroll.setRowHeaderView(numbers);
        scroll.getVerticalScrollBar().setUnitIncrement(18);
        add(scroll, BorderLayout.CENTER);
        addHierarchyListener(event -> {
            if ((event.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0 && isShowing()) {
                SwingUtilities.invokeLater(this::revealHighlight);
            }
        });
    }

    void setCode(String value, int startLine) {
        highlightedLine = -1;
        code.getHighlighter().removeAllHighlights();
        numbers.getHighlighter().removeAllHighlights();
        code.setText(value.stripIndent());
        code.setCaretPosition(0);
        int count = code.getLineCount();
        StringBuilder rows = new StringBuilder();
        for (int i = 0; i < count; i++) rows.append(startLine + i).append('\n');
        numbers.setText(rows.toString());
        numbers.setCaretPosition(0);
    }

    void highlight(int first, int last) {
        int startLine = Math.max(0, first);
        int endLine = Math.min(code.getLineCount() - 1, last);
        if (startLine > endLine) return;
        highlightedLine = startLine;
        highlightRows(code, startLine, endLine, Theme.CODE_HIGHLIGHT);
        highlightRows(numbers, startLine, endLine, Theme.GUTTER_HIGHLIGHT);
        if (isShowing()) SwingUtilities.invokeLater(this::revealHighlight);
    }

    private void revealHighlight() {
        if (!isShowing() || highlightedLine < 0) return;
        try {
            Rectangle2D line = code.modelToView2D(code.getLineStartOffset(highlightedLine));
            JViewport viewport = scroll.getViewport();
            Rectangle visible = viewport.getViewRect();
            if (line == null || visible.height <= 0
                    || (line.getY() >= visible.y && line.getMaxY() <= visible.getMaxY())) return;
            int y = (int) Math.floor(line.getY() - 2 * line.getHeight());
            int maxY = Math.max(0, code.getHeight() - visible.height);
            viewport.setViewPosition(new Point(visible.x, Math.max(0, Math.min(maxY, y))));
        } catch (BadLocationException ignored) { }
    }

    private static void highlightRows(JTextArea area, int first, int last, Color color) {
        try {
            int start = area.getLineStartOffset(first);
            int lastStart = area.getLineStartOffset(last);
            int end = area.getLineEndOffset(last);
            area.getHighlighter().addHighlight(start, end, (g, from, to, bounds, component) -> {
                try {
                    Rectangle2D top = component.modelToView2D(from);
                    Rectangle2D bottom = component.modelToView2D(lastStart);
                    if (top == null || bottom == null) return;
                    int y = (int) Math.floor(top.getY());
                    int height = (int) Math.ceil(bottom.getMaxY()) - y;
                    g.setColor(color);
                    g.fillRect(0, y, component.getWidth(), height);
                } catch (BadLocationException ignored) { }
            });
            area.repaint();
        } catch (BadLocationException ignored) { }
    }
}
