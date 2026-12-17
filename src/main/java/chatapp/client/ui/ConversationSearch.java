package chatapp.client.ui;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.event.*;
import java.awt.*;

/** 현재 방에서 수신한 메시지 본문을 찾는 검색창. */
final class ConversationSearch extends JPanel {
    private final JTextField field = Theme.searchField("conversationQuery");
    private final JLabel count = Theme.label("", 12, false);
    private final JButton older = button("olderMatch", "↑", "이전 결과");
    private final JButton newer = button("newerMatch", "↓", "다음 결과");

    ConversationSearch(ConversationView transcript, JTextField composer) {
        super(new BorderLayout(8, 0));
        setName("conversationSearch");
        setOpaque(false);
        setBorder(new EmptyBorder(2, 18, 8, 18));
        field.setBorder(new EmptyBorder(8, 34, 8, 8));
        field.putClientProperty("placeholder", "대화 내용 검색");
        field.setToolTipText("현재 방의 일반 메시지와 답장 본문 검색 · Enter 다음 · Shift+Enter 이전 · Esc 닫기");
        field.getAccessibleContext().setAccessibleName("대화 내용 검색");
        add(field, BorderLayout.CENTER);
        count.setName("matchCount");
        JPanel controls = Theme.panel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
        controls.add(count);
        controls.add(older);
        controls.add(newer);
        JButton close = button("closeConversationSearch", "×", "검색 닫기");
        controls.add(close);
        add(controls, BorderLayout.EAST);
        Runnable dismiss = () -> { reset(); composer.requestFocusInWindow(); };
        close.addActionListener(event -> dismiss.run());
        older.addActionListener(event -> transcript.stepMatch(-1));
        newer.addActionListener(event -> transcript.stepMatch(1));
        field.addActionListener(event -> transcript.stepMatch(1));
        field.registerKeyboardAction(event -> transcript.stepMatch(-1), KeyStroke.getKeyStroke("shift ENTER"), WHEN_FOCUSED);
        field.getDocument().addDocumentListener(new DocumentListener() {
            public void insertUpdate(DocumentEvent e) { transcript.search(field.getText()); }
            public void removeUpdate(DocumentEvent e) { transcript.search(field.getText()); }
            public void changedUpdate(DocumentEvent e) { transcript.search(field.getText()); }
        });
        transcript.onSearchResults((current, total) -> {
            count.setText(field.getText().isBlank() ? "" : total == 0 ? "결과 없음" : current + " / " + total);
            older.setEnabled(total > 1);
            newer.setEnabled(total > 1);
        });
        setVisible(false);
    }

    void open() {
        setVisible(true);
        field.requestFocusInWindow();
        field.selectAll();
    }

    void reset() {
        setVisible(false);
        field.setText("");
    }

    private static JButton button(String name, String text, String description) {
        JButton button = Theme.button(text, false);
        button.setName(name);
        button.setToolTipText(description);
        button.getAccessibleContext().setAccessibleName(description);
        button.setBorder(new EmptyBorder(6, 10, 6, 10));
        return button;
    }
}
