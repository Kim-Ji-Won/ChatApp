package chatapp;

import chatapp.client.ui.ChatPanel;
import chatapp.client.ui.ConversationView;
import chatapp.common.Message;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static chatapp.Week3Checks.*;

public final class TypingChecks {
    private static int checks;

    public static void main(String[] args) throws Exception {
        ChatPanel panel = edt(ChatPanel::new);
        try (var peer = new TestPeer()) {
            set(panel, "nickname", "지원");
            set(panel, "port", Integer.toString(peer.port()));
            click(panel, "connect");
            peer.accept();
            peer.take();
            peer.send(Message.of("WELCOME", "지원"), Message.of("ROOMS", "r", "실습", "3"));
            await(() -> size(panel, "roomList") == 1);
            openRoom(panel, 0);
            peer.take();
            join(peer, panel);

            set(panel, "whisperInput", "비공개 초안");
            set(panel, "messageInput", "　 ");
            check(peer.noRequest(), "귓속말과 공백은 입력 상태를 전송하지 않음");
            set(panel, "messageInput", "안녕");
            expectState(peer, "1");
            Thread.sleep(900);
            set(panel, "messageInput", "안녕하세요");
            check(peer.noRequest(), "연속 입력은 시작 신호를 반복하지 않음");
            long afterEdit = System.nanoTime();
            expectState(peer, "0");
            check(System.nanoTime() - afterEdit >= TimeUnit.MILLISECONDS.toNanos(2450),
                    "마지막 편집을 기준으로 약 3초 뒤 중지");
            check(text(panel, "messageInput").equals("안녕하세요"), "유휴 시 초안 유지");
            set(panel, "messageInput", "계속");
            expectState(peer, "1");
            set(panel, "messageInput", "");
            expectState(peer, "0");

            peer.send(changed("x", "정윤", "1"), changed("r", "지원", "1"));
            flushEvents(peer, panel, "격리");
            check(!ui(() -> find(panel, "typingDots") != null), "다른 방과 내 입력 상태는 표시하지 않음");
            peer.send(changed("r", "정윤", "1"), changed("r", "정윤", "1"), changed("r", "민수", "1"),
                    changed("r", "정윤", "0"));
            flushEvents(peer, panel, "동시");
            check(ui(() -> find(panel, "typingDots") != null), "한 사람이 멈춰도 다른 사람이 입력 중이면 표시 유지");
            check(ui(() -> find(panel, "typingDots").getParent() == find(panel, "transcript")),
                    "입력 중 말풍선은 대화 목록 안에 표시");
            peer.send(Message.of("ROOM_USERS", "r", "지원", "정윤"));
            flushEvents(peer, panel, "퇴장");
            check(!ui(() -> find(panel, "typingDots") != null), "입력 중인 마지막 상대가 퇴장하면 숨김");

            set(panel, "messageInput", "남겨둘 초안");
            expectState(peer, "1");
            leaveViaMenu(panel);
            expectState(peer, "0");
            check(peer.take().equals(Message.of("ROOM_LEAVE")), "퇴장 전에 입력 상태 해제");
            peer.send(Message.of("ROOM_LEFT"));
            await(() -> visible(panel, "roomList"));
            openRoom(panel, 0);
            peer.take();
            join(peer, panel);
            check(text(panel, "messageInput").equals("남겨둘 초안") && peer.noRequest(),
                    "재입장 시 초안 복원은 입력 시작으로 전송하지 않음");

            set(panel, "messageInput", "구버전 확인");
            expectState(peer, "1");
            click(panel, "send");
            expectState(peer, "0");
            check(peer.take().equals(Message.of("CHAT_SEND", "구버전 확인")), "채팅 전송은 입력 상태 응답을 기다리지 않음");
            peer.send(Message.of("ERROR", "UNSUPPORTED", "지원하지 않는 요청: TYPING_SET"));
            flushEvents(peer, panel, "구버전");
            check(!enabled(panel, "send"), "구버전 입력 상태 오류가 채팅 응답 대기를 해제하지 않음");
            peer.send(Message.of("CHAT_MESSAGE", "r", "지원", "구버전 확인"));
            await(() -> text(panel, "messageInput").isEmpty());
            set(panel, "messageInput", "다음 대화");
            check(peer.noRequest() && enabled(panel, "send"), "미지원 서버에서도 다음 채팅 가능");
        } finally {
            edt(() -> { panel.close(); return null; });
        }
        System.out.println("PASS WEEK5: " + checks + " checks");
    }

    private static Message changed(String room, String nick, String flag) {
        return Message.of("TYPING_CHANGED", room, nick, flag);
    }

    private static void expectState(TestPeer peer, String flag) throws Exception {
        check(peer.take().equals(Message.of("TYPING_SET", "r", flag)), "입력 상태 " + flag + "와 방 ID만 전송");
    }

    private static void join(TestPeer peer, ChatPanel panel) throws Exception {
        peer.send(Message.of("ROOM_JOINED", "r", "실습"), Message.of("ROOM_USERS", "r", "지원", "정윤", "민수"));
        await(() -> size(panel, "users") == 3);
    }

    private static void flushEvents(TestPeer peer, ChatPanel panel, String marker) throws Exception {
        peer.send(Message.of("SYSTEM", "r", marker));
        await(() -> ui(() -> ((ConversationView)find(panel, "transcript")).getText().contains(marker)));
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(15);
        if (!condition.getAsBoolean()) throw new AssertionError("화면 이벤트 대기 시간 초과");
    }

    private static void check(boolean result, String label) {
        if (!result) throw new AssertionError(label);
        checks++;
        System.out.println("PASS " + label);
    }
}
