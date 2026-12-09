package com.cluster.ui.component;

import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.font.GlyphVector;
import java.awt.geom.Rectangle2D;

/** Custom rounded hover button supporting centered emoji and text rendering. */
public class ModernButton extends JButton {
    private Color bgColor;
    private Color hoverColor;
    private final int radius;
    private boolean isHovered = false;
    private String icon = "";
    private String label = "";

    public ModernButton(String text, Color bg, Color fg, int fontSize, int radius) {
        super(text);
        this.bgColor = bg;
        this.hoverColor = lighten(bg, 1.15f);
        this.radius = radius;
        parseText(text);

        setFont(new Font("Segoe UI", Font.BOLD, fontSize));
        setForeground(fg);
        setContentAreaFilled(false);
        setFocusPainted(false);
        setBorderPainted(false);
        setCursor(new Cursor(Cursor.HAND_CURSOR));

        addMouseListener(new MouseAdapter() {
            @Override
            public void mouseEntered(MouseEvent e) {
                isHovered = true;
                repaint();
            }

            @Override
            public void mouseExited(MouseEvent e) {
                isHovered = false;
                repaint();
            }
        });
    }

    @Override
    public void setText(String text) {
        super.setText(text);
        parseText(text);
        repaint();
    }

    private void parseText(String raw) {
        if (raw == null || raw.isEmpty()) {
            this.icon = "";
            this.label = "";
            return;
        }
        int firstCp = raw.codePointAt(0);
        int charCount = Character.charCount(firstCp);
        if (firstCp >= 0x2000 || Character.isSurrogate(raw.charAt(0))) {
            String iconStr = new String(Character.toChars(firstCp));
            int nextIdx = charCount;
            if (nextIdx < raw.length() && raw.charAt(nextIdx) == '\uFE0F') {
                iconStr += "\uFE0F";
                nextIdx++;
            }
            this.icon = iconStr;
            this.label = raw.substring(nextIdx).trim();
        } else {
            this.icon = "";
            this.label = raw;
        }
    }

    public void setBackgroundColor(Color c) {
        this.bgColor = c;
        this.hoverColor = lighten(c, 1.15f);
        repaint();
    }

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

        Color currentBg = !isEnabled() ? new Color(60, 60, 68) : (isHovered ? hoverColor : bgColor);
        g2.setColor(currentBg);
        g2.fillRoundRect(0, 0, getWidth(), getHeight(), radius, radius);

        g2.setColor(isEnabled() ? getForeground() : ClusterTheme.COLOR_TEXT_MUTED);

        Font textFont = getFont();
        Font emojiFont = new Font("Segoe UI Emoji", Font.PLAIN, textFont.getSize() + 1);
        FontMetrics fmText = g2.getFontMetrics(textFont);
        FontMetrics fmEmoji = g2.getFontMetrics(emojiFont);

        boolean hasIcon = (icon != null && !icon.isEmpty());
        boolean hasLabel = (label != null && !label.isEmpty());

        if (hasIcon && hasLabel) {
            int iconW = fmEmoji.stringWidth(icon);
            int labelW = fmText.stringWidth(label);
            int spacing = 8;
            int totalW = iconW + spacing + labelW;
            int startX = Math.max(4, (getWidth() - totalW) / 2);

            GlyphVector gv = textFont.createGlyphVector(g2.getFontRenderContext(), label);
            Rectangle2D vb = gv.getVisualBounds();
            int textY = (int) Math.round((getHeight() - vb.getHeight()) / 2.0 - vb.getY());

            g2.setFont(emojiFont);
            g2.drawString(icon, startX, textY);

            g2.setFont(textFont);
            g2.drawString(label, startX + iconW + spacing, textY);
        } else if (hasLabel) {
            GlyphVector gv = textFont.createGlyphVector(g2.getFontRenderContext(), label);
            Rectangle2D vb = gv.getVisualBounds();
            int startX = Math.max(4, (int) Math.round((getWidth() - vb.getWidth()) / 2.0 - vb.getX()));
            int textY = (int) Math.round((getHeight() - vb.getHeight()) / 2.0 - vb.getY());

            g2.setFont(textFont);
            g2.drawString(label, startX, textY);
        } else if (hasIcon) {
            int iconW = fmEmoji.stringWidth(icon);
            int startX = (getWidth() - iconW) / 2;
            int textY = (getHeight() + fmEmoji.getAscent() - fmEmoji.getDescent()) / 2;
            g2.setFont(emojiFont);
            g2.drawString(icon, startX, textY);
        }

        g2.dispose();
    }

    private static Color lighten(Color c, float factor) {
        int r = Math.min(255, (int)(c.getRed() * factor));
        int g = Math.min(255, (int)(c.getGreen() * factor));
        int b = Math.min(255, (int)(c.getBlue() * factor));
        return new Color(r, g, b, c.getAlpha());
    }
}
