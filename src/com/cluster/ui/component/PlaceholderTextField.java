package com.cluster.ui.component;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.border.LineBorder;
import java.awt.*;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;

/** Dark-themed text field with muted placeholder text when empty and unfocused. */
public class PlaceholderTextField extends JTextField {
    private static final long serialVersionUID = 1L;
    private String placeholder;

    public PlaceholderTextField() {
        this("", "");
    }

    public PlaceholderTextField(String placeholder) {
        this("", placeholder);
    }

    public PlaceholderTextField(String text, String placeholder) {
        super(text != null ? text : "");
        this.placeholder = placeholder != null ? placeholder : "";
        setBackground(ClusterTheme.COLOR_BG_INPUT);
        setForeground(ClusterTheme.COLOR_TEXT_PRIMARY);
        setCaretColor(ClusterTheme.COLOR_TEXT_PRIMARY);
        setFont(new Font("Segoe UI", Font.PLAIN, 12));
        setBorder(BorderFactory.createCompoundBorder(
                new LineBorder(ClusterTheme.COLOR_BORDER, 1),
                new EmptyBorder(6, 10, 6, 10)
        ));
        addFocusListener(new FocusAdapter() {
            @Override
            public void focusGained(FocusEvent e) {
                repaint();
            }

            @Override
            public void focusLost(FocusEvent e) {
                repaint();
            }
        });
    }

    public void setPlaceholder(String placeholder) {
        this.placeholder = placeholder;
        repaint();
    }

    public String getPlaceholder() {
        return placeholder;
    }

    @Override
    protected void paintComponent(Graphics g) {
        super.paintComponent(g);
        if ((getText() == null || getText().isEmpty()) && placeholder != null && !placeholder.isEmpty() && !isFocusOwner()) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g2.setColor(ClusterTheme.COLOR_TEXT_MUTED);
            g2.setFont(getFont());
            Insets insets = getInsets();
            FontMetrics fm = g2.getFontMetrics();
            int x = insets.left;
            int y = (getHeight() - fm.getHeight()) / 2 + fm.getAscent();
            g2.drawString(placeholder, x, y);
            g2.dispose();
        }
    }
}
