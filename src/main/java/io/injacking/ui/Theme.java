package io.injacking.ui;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.plaf.ColorUIResource;
import javax.swing.plaf.basic.BasicButtonUI;
import javax.swing.plaf.basic.BasicScrollBarUI;
import javax.swing.plaf.basic.BasicTabbedPaneUI;
import java.awt.*;

final class Theme {
    static final Color NAV = new Color(24, 24, 24);
    static final Color BG = new Color(246, 246, 246);
    static final Color INK = new Color(30, 30, 30);
    static final Color MUTED = new Color(108, 108, 108);
    static final Color LINE = new Color(224, 224, 224);
    static final Color SOFT = new Color(250, 250, 250);
    static final Color SELECTED = new Color(232, 232, 232);
    static final Color NAV_TEXT = new Color(218, 218, 218);
    static final Color NAV_MUTED = new Color(160, 160, 160);
    static final Color REVIEW_SELECTED = new Color(231, 240, 255);
    static final Color REVIEW_ACCENT = new Color(49, 105, 186);
    static final Color REVIEW_INK = new Color(24, 64, 120);
    static final Color HIGH_INK = new Color(165, 37, 58);
    static final Color CURRENT_HEADER = new Color(253, 241, 243);
    static final Color SUGGESTION_INK = new Color(25, 99, 69);
    static final Color SUGGESTION_HEADER = new Color(234, 247, 240);
    static final Color WARNING_INK = new Color(132, 73, 12);
    static final Color SOURCE_HEADER = new Color(255, 246, 223);
    static final Color CODE_HIGHLIGHT = new Color(255, 238, 194);
    static final Color GUTTER_HIGHLIGHT = new Color(255, 224, 150);
    private Theme() {}

    static void install() {
        for (String key : new String[]{"control", "info", "Panel.background", "Button.background", "ComboBox.background",
                "TabbedPane.background", "ScrollBar.background", "ScrollPane.background"}) UIManager.put(key, new ColorUIResource(BG));
        for (String key : new String[]{"text", "controlText", "Button.foreground", "Label.foreground", "ComboBox.foreground",
                "TextField.foreground", "TabbedPane.foreground", "Table.foreground"}) UIManager.put(key, new ColorUIResource(INK));
        for (String key : new String[]{"textHighlight", "TextField.selectionBackground", "ComboBox.selectionBackground",
                "Table.selectionBackground", "TabbedPane.focus", "Tree.selectionBackground"}) UIManager.put(key, new ColorUIResource(SELECTED));
        for (String key : new String[]{"textHighlightText", "TextField.selectionForeground", "ComboBox.selectionForeground",
                "Table.selectionForeground", "Tree.selectionForeground"}) UIManager.put(key, new ColorUIResource(INK));
        for (String key : new String[]{"Button.font", "Label.font", "TextField.font", "ComboBox.font", "TabbedPane.font",
                "MenuItem.font", "OptionPane.messageFont", "OptionPane.buttonFont"}) UIManager.put(key, font(Font.PLAIN, 12));
        UIManager.put("TabbedPane.selected", Color.WHITE);
        UIManager.put("TabbedPane.contentAreaColor", Color.WHITE);
        UIManager.put("TabbedPane.borderHightlightColor", LINE);
        UIManager.put("TabbedPane.darkShadow", LINE);
        UIManager.put("TabbedPane.shadow", LINE);
        UIManager.put("TabbedPane.selectHighlight", Color.WHITE);
        UIManager.put("ComboBox.buttonBackground", BG);
        UIManager.put("ComboBox.buttonDarkShadow", LINE);
        UIManager.put("ComboBox.buttonShadow", LINE);
        UIManager.put("ComboBox.buttonHighlight", Color.WHITE);
        UIManager.put("TextField.caretForeground", INK);
        UIManager.put("ProgressBar.foreground", INK);
        UIManager.put("SplitPane.background", BG);
        UIManager.put("SplitPane.highlight", BG);
        UIManager.put("SplitPane.shadow", BG);
        UIManager.put("SplitPane.darkShadow", BG);
        UIManager.put("Table.focusCellHighlightBorder", BorderFactory.createEmptyBorder());
        UIManager.put("TableHeader.cellBorder", BorderFactory.createMatteBorder(0, 0, 1, 0, LINE));
        UIManager.put("Tree.hash", MUTED);
        UIManager.put("Tree.expandedIcon", new TreeArrow(true));
        UIManager.put("Tree.collapsedIcon", new TreeArrow(false));
    }

    static Font font(int style, int size) { return new Font(Font.DIALOG, style, size); }
    static JLabel label(String text, int size, Color color) {
        JLabel label = new JLabel(text);
        label.putClientProperty("html.disable", Boolean.TRUE);
        label.setFont(font(Font.PLAIN, size));
        label.setForeground(color);
        return label;
    }
    static JPanel panel(LayoutManager layout, Color color) {
        JPanel panel = new JPanel(layout);
        panel.setBackground(color);
        return panel;
    }
    static JButton button(String title, boolean primary) {
        JButton button = new JButton(title);
        button.setFont(font(Font.BOLD, 12));
        button.setForeground(primary ? Color.WHITE : INK);
        button.setBackground(primary ? INK : Color.WHITE);
        button.setUI(new BasicButtonUI() {
            @Override public void paint(Graphics g, JComponent c) {
                super.paint(g, c);
                if (c.hasFocus()) {
                    g.setColor(primary ? Color.WHITE : MUTED);
                    g.drawRect(3, 3, c.getWidth() - 7, c.getHeight() - 7);
                }
            }
        });
        button.setOpaque(true);
        button.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(primary ? INK : LINE), new EmptyBorder(9, 13, 9, 13)));
        button.setFocusPainted(false);
        button.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        button.addChangeListener(e -> {
            boolean active = button.isEnabled();
            button.setForeground(active ? (primary ? Color.WHITE : INK) : MUTED);
            button.setBackground(!active ? BG : button.getModel().isRollover()
                    ? (primary ? new Color(55, 55, 55) : SOFT) : (primary ? INK : Color.WHITE));
        });
        return button;
    }

    static void scrollPane(JScrollPane pane) {
        scrollPane(pane, Color.WHITE);
    }

    static void scrollPane(JScrollPane pane, Color background) {
        pane.setBorder(null);
        pane.setViewportBorder(null);
        pane.getViewport().setBorder(null);
        pane.getViewport().setBackground(background);
        for (JScrollBar bar : new JScrollBar[]{pane.getVerticalScrollBar(), pane.getHorizontalScrollBar()}) {
            bar.setUnitIncrement(20);
            bar.setPreferredSize(bar.getOrientation() == Adjustable.VERTICAL ? new Dimension(9, 0) : new Dimension(0, 9));
            bar.setUI(new BasicScrollBarUI() {
                @Override protected void configureScrollBarColors() {
                    thumbColor = background.equals(NAV) ? MUTED : new Color(190, 190, 190);
                    trackColor = background.equals(NAV) ? NAV : SOFT;
                }
                @Override protected JButton createDecreaseButton(int orientation) { return emptyArrow(); }
                @Override protected JButton createIncreaseButton(int orientation) { return emptyArrow(); }
                private JButton emptyArrow() {
                    JButton button = new JButton();
                    button.setPreferredSize(new Dimension(0, 0));
                    button.setMinimumSize(new Dimension(0, 0));
                    button.setMaximumSize(new Dimension(0, 0));
                    return button;
                }
            });
        }
    }

    static void tabs(JTabbedPane tabs) {
        tabs.setBackground(Color.WHITE);
        tabs.setUI(new BasicTabbedPaneUI() {
            @Override protected void installDefaults() {
                super.installDefaults();
                tabInsets = new Insets(9, 13, 9, 13);
                contentBorderInsets = new Insets(8, 0, 0, 0);
                tabAreaInsets = new Insets(0, 0, 0, 0);
                selectedTabPadInsets = new Insets(0, 0, 0, 0);
            }
            @Override protected void paintTabBackground(Graphics g, int placement, int index, int x, int y, int w, int h, boolean selected) {
                g.setColor(Color.WHITE);
                g.fillRect(x, y, w, h);
            }
            @Override protected void paintTabBorder(Graphics g, int placement, int index, int x, int y, int w, int h, boolean selected) {
                g.setColor(selected ? INK : LINE);
                g.fillRect(x, y + h - (selected ? 2 : 1), w, selected ? 2 : 1);
            }
            @Override protected void paintContentBorder(Graphics g, int placement, int index) {}
            @Override protected void paintFocusIndicator(Graphics g, int placement, Rectangle[] rectangles, int index,
                                                          Rectangle iconRect, Rectangle textRect, boolean selected) {
                if (tabs.hasFocus() && selected) {
                    Rectangle r = rectangles[index];
                    g.setColor(MUTED);
                    g.drawRect(r.x + 3, r.y + 3, r.width - 7, r.height - 7);
                }
            }
        });
    }

    private record TreeArrow(boolean expanded) implements Icon {
        public int getIconWidth() { return 10; }
        public int getIconHeight() { return 10; }
        public void paintIcon(Component c, Graphics g, int x, int y) {
            g.setColor(NAV_MUTED);
            if (expanded) {
                g.drawLine(x + 2, y + 3, x + 5, y + 6);
                g.drawLine(x + 5, y + 6, x + 8, y + 3);
            } else {
                g.drawLine(x + 3, y + 2, x + 6, y + 5);
                g.drawLine(x + 6, y + 5, x + 3, y + 8);
            }
        }
    }
}
