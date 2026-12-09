package com.cluster.ui.component;

import javax.swing.*;
import java.awt.*;

/** Thin vertical divider line component for radar and telemetry bars. */
public class VerticalDivider extends JComponent {
    private final int dividerHeight;

    public VerticalDivider(int height) {
        this.dividerHeight = height;
        setPreferredSize(new Dimension(1, height));
        setMinimumSize(new Dimension(1, height));
        setMaximumSize(new Dimension(1, height));
        setOpaque(false);
    }

    @Override
    protected void paintComponent(Graphics g) {
        super.paintComponent(g);
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setColor(ClusterTheme.COLOR_BORDER);
        int y = (getHeight() - dividerHeight) / 2;
        g2.drawLine(0, Math.max(0, y), 0, Math.max(0, y) + dividerHeight);
        g2.dispose();
    }
}
