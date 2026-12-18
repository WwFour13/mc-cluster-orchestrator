package com.cluster.ui.component;

import com.cluster.cluster.ClusterRegistry;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.border.LineBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.text.JTextComponent;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.net.URI;
import java.nio.file.Path;
import java.util.function.Consumer;

/** Shared dark-theme palette and Swing component helpers for the cluster orchestrator UI. */
public final class ClusterTheme {

    public static final Color COLOR_BG_DARK = new Color(18, 18, 22);        // Deep charcoal
    public static final Color COLOR_BG_CARD = new Color(28, 28, 34);        // Card surface
    public static final Color COLOR_BG_INPUT = new Color(36, 36, 44);       // Text fields
    public static final Color COLOR_BORDER = new Color(50, 50, 62);         // Subtle outline
    public static final Color COLOR_TEXT_PRIMARY = new Color(245, 245, 247); // Pure text
    public static final Color COLOR_TEXT_MUTED = new Color(156, 163, 175);  // Zinc-400
    public static final Color COLOR_EMERALD = new Color(16, 185, 129);      // Green #10b981
    public static final Color COLOR_BLUE = new Color(59, 130, 246);         // Blue #3b82f6
    public static final Color COLOR_ROSE = new Color(239, 68, 68);          // Crimson #ef4444
    public static final Color COLOR_AMBER = new Color(245, 158, 11);        // Amber #f59e0b
    public static final Color COLOR_PURPLE = new Color(139, 92, 246);       // Violet #8b5cf6

    private ClusterTheme() {}

    public static PlaceholderTextField createDarkTextField(String placeholder) {
        return new PlaceholderTextField("", placeholder);
    }

    public static PlaceholderTextField createDarkTextFieldWithText(String text) {
        return new PlaceholderTextField(text, "");
    }

    public static void styleDarkComboBox(JComboBox<?> box) {
        box.setBackground(COLOR_BG_CARD);
        box.setForeground(COLOR_TEXT_PRIMARY);
        box.setFocusable(false);
        box.setBorder(BorderFactory.createCompoundBorder(
                new LineBorder(COLOR_BORDER, 1),
                new EmptyBorder(2, 8, 2, 8)
        ));

        box.setUI(new javax.swing.plaf.basic.BasicComboBoxUI() {
            @Override
            protected JButton createArrowButton() {
                JButton btn = new JButton("▼");
                btn.setFont(new Font("Segoe UI", Font.PLAIN, 10));
                btn.setForeground(COLOR_TEXT_MUTED);
                btn.setBackground(COLOR_BG_CARD);
                btn.setBorder(BorderFactory.createEmptyBorder(0, 4, 0, 4));
                btn.setContentAreaFilled(false);
                btn.setFocusPainted(false);
                btn.setOpaque(false);
                return btn;
            }

            @Override
            public void paintCurrentValueBackground(Graphics g, Rectangle bounds, boolean hasFocus) {
                g.setColor(COLOR_BG_CARD);
                g.fillRect(bounds.x, bounds.y, bounds.width, bounds.height);
            }
        });

        box.setRenderer(new DefaultListCellRenderer() {
            private static final long serialVersionUID = 1L;
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean isSelected, boolean cellHasFocus) {
                JLabel lbl = (JLabel) super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
                lbl.setFont(new Font("Segoe UI", Font.BOLD, 13));
                lbl.setBorder(new EmptyBorder(6, 12, 6, 12));
                if (isSelected) {
                    lbl.setBackground(COLOR_BLUE);
                    lbl.setForeground(Color.WHITE);
                } else {
                    lbl.setBackground(COLOR_BG_CARD);
                    lbl.setForeground(COLOR_TEXT_PRIMARY);
                }
                if (value instanceof ClusterRegistry.ClusterProfile cp) {
                    lbl.setText(cp.name);
                } else if (value != null) {
                    lbl.setText(value.toString());
                }
                return lbl;
            }
        });
    }

    public static void styleDarkSpinner(JSpinner spinner, int width, int height) {
        spinner.setBackground(COLOR_BG_INPUT);
        spinner.setBorder(BorderFactory.createCompoundBorder(
                new LineBorder(COLOR_BORDER, 1),
                new EmptyBorder(1, 4, 1, 1)
        ));
        spinner.setPreferredSize(new Dimension(width, height));
        spinner.setMaximumSize(new Dimension(width, height));

        JComponent editor = spinner.getEditor();
        if (editor instanceof JSpinner.DefaultEditor defaultEditor) {
            JFormattedTextField tf = defaultEditor.getTextField();
            tf.setBackground(COLOR_BG_INPUT);
            tf.setForeground(COLOR_TEXT_PRIMARY);
            tf.setCaretColor(COLOR_TEXT_PRIMARY);
            tf.setFont(new Font("Segoe UI", Font.BOLD, 12));
            tf.setHorizontalAlignment(JTextField.CENTER);
            tf.setBorder(BorderFactory.createEmptyBorder(0, 4, 0, 4));
        }

        for (Component c : spinner.getComponents()) {
            if (c instanceof JButton btn) {
                btn.setBackground(COLOR_BG_CARD);
                btn.setForeground(COLOR_TEXT_MUTED);
                btn.setBorder(new LineBorder(COLOR_BORDER, 1));
                btn.setFocusPainted(false);
                btn.setFocusable(false);
            }
        }
    }

    public static JPanel createLabeledRow(String label, JComponent comp) {
        JPanel p = new JPanel(new BorderLayout(10, 0));
        p.setOpaque(false);
        p.setPreferredSize(new Dimension(0, 36));
        p.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));

        JLabel l = new JLabel(label);
        l.setPreferredSize(new Dimension(180, 36));
        l.setFont(new Font("Segoe UI", Font.BOLD, 12));
        l.setForeground(COLOR_TEXT_MUTED);

        comp.setPreferredSize(new Dimension(0, 36));
        comp.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));

        p.add(l, BorderLayout.WEST);
        p.add(comp, BorderLayout.CENTER);
        return p;
    }

    public static String escapeHtml(String text) {
        if (text == null) return "";
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    public static void copyToClipboard(String str) {
        try {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(str), null);
        } catch (Exception ignored) {}
    }

    public static void openPathInExplorer(Path p) {
        try {
            Desktop.getDesktop().open(p.toFile());
        } catch (Exception ignored) {}
    }

    public static void openWebUrl(String url, Consumer<String> errorLogger) {
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(new URI(url));
            } else {
                String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
                if (os.contains("win")) {
                    new ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", url).start();
                } else if (os.contains("mac")) {
                    new ProcessBuilder("open", url).start();
                } else {
                    new ProcessBuilder("xdg-open", url).start();
                }
            }
        } catch (Exception ex) {
            if (errorLogger != null) {
                errorLogger.accept("[ERROR] Failed to open URL: " + ex.getMessage());
            }
        }
    }

    public static void addSimpleDocumentListener(JTextComponent field, Runnable onChange) {
        if (field == null || onChange == null) return;
        field.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { onChange.run(); }
            @Override public void removeUpdate(DocumentEvent e) { onChange.run(); }
            @Override public void changedUpdate(DocumentEvent e) { onChange.run(); }
        });
    }
}
