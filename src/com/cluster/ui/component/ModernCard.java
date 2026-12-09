package com.cluster.ui.component;

import javax.swing.*;
import java.awt.*;

/** Rounded dark-theme card container with configurable background and border colors. */
public class ModernCard extends JPanel {
    private final int radius;
    private Color customBg = null;
    private Color customBorder = null;

    public ModernCard() {
        this(12);
    }

    public ModernCard(int radius) {
        this.radius = radius;
        setOpaque(false);
    }

    public void setCustomColors(Color bg, Color border) {
        this.customBg = bg;
        this.customBorder = border;
        repaint();
    }

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setColor(customBg != null ? customBg : ClusterTheme.COLOR_BG_CARD);
        g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, radius, radius);
        g2.setColor(customBorder != null ? customBorder : ClusterTheme.COLOR_BORDER);
        g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, radius, radius);
        g2.dispose();
        super.paintComponent(g);
    }
}
