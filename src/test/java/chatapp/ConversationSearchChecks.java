package chatapp;

import chatapp.client.ui.ChatPanel;
import chatapp.client.ui.ConversationView;
import javax.swing.*;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import static chatapp.Week3Checks.*;

public final class ConversationSearchChecks {
    private static int checks;
    public static void main(String[] args) throws Exception {
        ChatPanel panel = edt(ChatPanel::new);
        try {
            String name = "가나다라마바사아자차카타파하테스트";
            set(panel, "nickname", name);
            click(panel, "demo");
            await(() -> size(panel, "roomList") == 4);
            for (String component : new String[]{"lobbyProfile", "roomProfile"}) {
                check(ui(() -> {
                    JLabel profile = (JLabel)find(panel, component);
                    return profile.getText().endsWith("…") && profile.getPreferredSize().width <= 148
                            && profile.getToolTipText().endsWith(name) && profile.getAccessibleContext().getAccessibleName().endsWith(name);
                }), component + " 말줄임과 전체 닉네임");
            }
            openRoom(panel, 1);
            await(() -> visible(panel, "messageInput"));
            clickRoomMenu(panel, "대화 검색");
            check(visible(panel, "conversationQuery"), "더보기에서 검색창 열기");
            ConversationView view = edt(() -> (ConversationView)find(panel, "transcript"));
            edt(() -> {
                view.addChat("정윤", "발표 DATA", false, "one", null);
                for (int i=0; i<22; i++) view.addMessage("정윤", "대화 " + i, false);
                view.addChat("지원", "data 확인", true, "two", new ConversationView.Quote("one", "정윤", "인용만"));
                view.addNotice("DATA 공지");
                view.addMessage("귓속말", "DATA 비공개", false);
                return null;
            });
            snapshot(panel, "week5-search-room", 960, 680);
            set(panel, "conversationQuery", "DaTa");
            check(count(panel).equals("2 / 2"), "일반 대화·답장 본문에서 최신 일치 선택");
            int bottom = viewportY(panel);
            click(panel, "olderMatch");
            check(count(panel).equals("1 / 2") && viewportY(panel) < bottom, "이전 말풍선 위치로 스크롤");
            edt(() -> { view.addChat("정윤", "다음 data", false, UUID.randomUUID().toString(), null); return null; });
            check(count(panel).equals("1 / 3"), "검색 중 수신해도 보던 결과 유지");
            click(panel, "olderMatch");
            check(count(panel).equals("3 / 3"), "경계에서 마지막 결과로 순환");
            edt(() -> { ((JTextField)find(panel, "conversationQuery")).postActionEvent(); return null; });
            check(count(panel).equals("1 / 3"), "Enter로 다음 결과 순환");
            set(panel, "conversationQuery", "인용만");
            check(count(panel).equals("결과 없음") && !enabled(panel, "newerMatch"), "인용 사본은 별도 검색 결과에서 제외");
            click(panel, "closeConversationSearch");
            check(!visible(panel, "conversationQuery") && text(panel, "conversationQuery").isEmpty(), "닫으면 검색 초기화");
            key(panel, "messageInput", "meta F");
            check(visible(panel, "conversationQuery"), "⌘F로 열기");
            set(panel, "conversationQuery", "발표");
            check(count(panel).equals("1 / 1"), "한글 본문 검색");
            snapshot(panel, "week5-conversation-search", 960, 680);
            key(panel, "conversationQuery", "ESCAPE");
            check(!visible(panel, "conversationQuery"), "Esc로 닫기");
            key(panel, "messageInput", "ctrl F");
            set(panel, "conversationQuery", "발표");
            click(panel, "backToRooms"); openRoom(panel, 1);
            check(!visible(panel, "conversationQuery") && text(panel,"conversationQuery").isEmpty(), "방 목록으로 돌아가면 검색 종료");
        } finally { edt(() -> { panel.close(); return null; }); }
        System.out.println("PASS SEARCH: " + checks + " checks");
    }

    private static String count(ChatPanel panel) {
        return ui(() -> ((JLabel)find(panel, "matchCount")).getText());
    }
    private static int viewportY(ChatPanel panel) {
        return ui(() -> ((JScrollPane)find(panel,"messageScroll")).getViewport().getViewPosition().y);
    }
    private static void key(ChatPanel panel, String focus, String key) throws Exception {
        edt(() -> {
            KeyStroke stroke = KeyStroke.getKeyStroke(key);
            for (Component c=find(panel,focus); c!=null; c=c.getParent()) {
                if (!(c instanceof JComponent jc)) continue;
                Object binding=jc.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).get(stroke);
                if (binding!=null) {
                    jc.getActionMap().get(binding).actionPerformed(new ActionEvent(jc,0,key));
                    return null;
                }
            }
            throw new AssertionError(key);
        });
    }
    private static void await(BooleanSupplier condition) throws Exception {
        long end=System.nanoTime()+5_000_000_000L;
        while (!condition.getAsBoolean() && System.nanoTime()<end) Thread.sleep(15);
        if (!condition.getAsBoolean()) throw new AssertionError("화면 준비 시간 초과");
    }
    private static void check(boolean result, String label) {
        if (!result) throw new AssertionError(label);
        checks++;
        System.out.println("PASS " + label);
    }
}
