package chatapp.client.ui;

import javax.swing.*;
import java.awt.*;
import java.awt.event.HierarchyEvent;
import java.awt.geom.Ellipse2D;

/** 같은 방에서 입력 중인 사람이 있으면 대화 끝에 임시 수신 말풍선을 표시한다. */
final class TypingDots extends JPanel {
    static final int TAIL = 5;
    private final Timer animation = new Timer(40, event -> repaint());
    private long started;

    TypingDots() {
        setName("typingDots");
        setOpaque(true);
        setBackground(Theme.CHAT);
        setPreferredSize(new Dimension(TAIL + 58, 34));
        getAccessibleContext().setAccessibleName("상대방 입력 중");
        addHierarchyListener(event -> {
            if ((event.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) == 0) return;
            if (isShowing()) {
                started = System.nanoTime();
                animation.start();
            } else {
                animation.stop();
            }
        });
    }

    @Override protected void paintComponent(Graphics graphics) {
        super.paintComponent(graphics);
        Graphics2D g = (Graphics2D) graphics.create();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        ConversationView.paintBubble(g, TAIL, 0, getWidth() - TAIL, getHeight(), false, true);
        g.setColor(new Color(0x677B82));
        double cycle = ((System.nanoTime() - started) % 1_200_000_000L) / 1_200_000_000.0;
        for (int i = 0; i < 3; i++) {
            double phase = (cycle - 0.13 * i + 1) % 1;
            double lift = phase < 0.45 ? 3 * Math.sin(Math.PI * phase / 0.45) : 0;
            g.fill(new Ellipse2D.Double(TAIL + 15 + i * 11, 15 - lift, 6, 6));
        }
        g.dispose();
    }
}
