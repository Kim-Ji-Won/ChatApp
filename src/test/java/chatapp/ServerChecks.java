package chatapp;

import chatapp.common.Message;
import chatapp.server.ChatServer;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** 1주차 서버 검증: 클라이언트 3개 접속, 방 2개 메시지 분리, 퇴장·접속 종료 반영. */
public final class ServerChecks {
    private static int passed = 0;

    private static final class Client {
        final Socket socket;
        final DataInputStream in;
        final DataOutputStream out;
        String nickname;

        Client(int port) throws Exception {
            this(port, 0);
        }

        /** receiveBuffer > 0이면 연결 전에 수신 버퍼를 작게 설정한다(느린 수신자 재현용). */
        Client(int port, int receiveBuffer) throws Exception {
            socket = new Socket();
            if (receiveBuffer > 0) socket.setReceiveBufferSize(receiveBuffer);
            socket.connect(new InetSocketAddress("127.0.0.1", port));
            socket.setSoTimeout(2000);
            in = new DataInputStream(socket.getInputStream());
            out = new DataOutputStream(socket.getOutputStream());
        }

        void send(String type, String... fields) throws Exception {
            Message.of(type, fields).write(out);
        }

        /** HELLO 후 WELCOME·ROOMS까지 받는다. */
        void hello(String nick) throws Exception {
            nickname = nick;
            send("HELLO", nick);
            expect("WELCOME");
            expect("ROOMS");
        }

        Message expect(String type) throws Exception {
            Message message = Message.read(in);
            if (!message.type().equals(type)) throw new AssertionError(type + " 기대, 실제 " + message);
            return message;
        }

        void expectError(String code, String name) throws Exception {
            check(expect("ERROR").field(0).equals(code), name);
        }

        void expectSilence() throws Exception {
            socket.setSoTimeout(300);
            try {
                throw new AssertionError("수신되면 안 되는 메시지: " + Message.read(in));
            } catch (SocketTimeoutException expected) {
                // 정상
            } finally {
                socket.setSoTimeout(2000);
            }
        }

        /** 동시 요청 중 끼어드는 다른 알림(ROOMS·SYSTEM 등)은 무시하고 원하는 메시지가 올 때까지 읽는다. */
        Message drainUntil(String type) throws Exception {
            socket.setSoTimeout(5000);
            try {
                for (int i = 0; i < 200; i++) {
                    Message message = Message.read(in);
                    if (message.type().equals(type)) return message;
                }
            } finally {
                socket.setSoTimeout(2000);
            }
            throw new AssertionError(type + "를 200건 안에 받지 못함");
        }

        void expectClosed() throws Exception {
            try {
                throw new AssertionError("연결이 종료되어야 함, 수신: " + Message.read(in));
            } catch (EOFException expected) {
                // 정상
            }
        }

        void close() throws Exception {
            socket.close();
        }
    }

    private static void check(boolean condition, String name) {
        if (!condition) throw new AssertionError("실패: " + name);
        passed++;
        System.out.println("  OK  " + name);
    }

    private static boolean isUuid(String value) {
        try { return UUID.fromString(value).toString().equalsIgnoreCase(value); }
        catch (IllegalArgumentException invalid) { return false; }
    }

    public static void main(String[] args) throws Exception {
        ChatServer server = new ChatServer(0);
        Thread serverThread = new Thread(server::serve);
        serverThread.setDaemon(true);
        serverThread.start();
        int port = server.port();

        // 프레임 형식: ROOM_JOIN r1 → 길이 14 + "ROOM_JOIN\tcjE="
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        Message.of("ROOM_JOIN", "r1").write(new DataOutputStream(bytes));
        byte[] frame = bytes.toByteArray();
        check(frame.length == 18 && frame[3] == 14
                && new String(frame, 4, 14, StandardCharsets.UTF_8).equals("ROOM_JOIN\tcjE="), "프레임 예시(14바이트)");
        bytes.reset();
        Message.of("X", "a", "").write(new DataOutputStream(bytes));
        Message echoed = Message.read(new DataInputStream(new java.io.ByteArrayInputStream(bytes.toByteArray())));
        check(echoed.fields().equals(List.of("a", "")), "마지막 빈 필드 보존");

        Client a = new Client(port);
        Client b = new Client(port);
        Client c = new Client(port);

        // 접속: WELCOME → ROOMS
        a.send("HELLO", "정윤");
        check(a.expect("WELCOME").field(0).equals("정윤"), "WELCOME");
        check(a.expect("ROOMS").fields().isEmpty(), "방이 없으면 ROOMS 필드 0개");
        b.send("HELLO", "지원");
        b.expect("WELCOME");
        b.expect("ROOMS");

        // 닉네임 오류: ERROR 후 연결 종료
        Client duplicate = new Client(port);
        duplicate.send("HELLO", " 정윤 ");
        duplicate.expectError("NICKNAME_TAKEN", "닉네임 중복 거부(공백 제거 후 비교)");
        duplicate.expectClosed();
        Client invalid = new Client(port);
        invalid.send("HELLO", "");
        invalid.expectError("INVALID_NICKNAME", "빈 닉네임 거부");
        invalid.expectClosed();
        Client early = new Client(port);
        early.send("CHAT_SEND", "hello");
        early.expectError("UNSUPPORTED", "HELLO 전 요청 거부");
        early.expectClosed();

        // A가 방1 생성: ROOM_JOINED → ROOM_USERS → SYSTEM → ROOMS
        a.send("ROOM_CREATE", "방1");
        String room1 = a.expect("ROOM_JOINED").field(0);
        check(a.expect("ROOM_USERS").fields().equals(List.of(room1, "정윤")), "방 생성 후 ROOM_USERS");
        a.expect("SYSTEM");
        check(a.expect("ROOMS").fields().equals(List.of(room1, "방1", "1")), "요청자에게도 ROOMS 갱신");
        check(b.expect("ROOMS").fields().equals(List.of(room1, "방1", "1")), "다른 접속자 ROOMS 갱신(인원 1)");

        // B 입장
        b.send("ROOM_JOIN", room1);
        b.expect("ROOM_JOINED");
        check(b.expect("ROOM_USERS").fields().equals(List.of(room1, "정윤", "지원")), "입장자 ROOM_USERS");
        b.expect("SYSTEM");
        b.expect("ROOMS");
        check(a.expect("ROOM_USERS").fields().size() == 3, "기존 참가자 ROOM_USERS 갱신");
        a.expect("SYSTEM");
        check(a.expect("ROOMS").fields().get(2).equals("2"), "인원수 2 반영");

        // C 접속 후 방2 생성
        c.send("HELLO", "민수");
        c.expect("WELCOME");
        check(c.expect("ROOMS").fields().equals(List.of(room1, "방1", "2")), "접속 시 ROOMS 스냅샷");
        c.send("ROOM_CREATE", "방2");
        String room2 = c.expect("ROOM_JOINED").field(0);
        c.expect("ROOM_USERS");
        c.expect("SYSTEM");
        check(c.expect("ROOMS").fields().size() == 6, "방 2개 ROOMS");
        check(!room1.equals(room2), "방 ID 구분");
        check(a.expect("ROOMS").fields().size() == 6 && b.expect("ROOMS").fields().size() == 6, "방 안의 사용자도 ROOMS 수신");

        // 방별 채팅 분리(보낸 사람 포함)
        a.send("CHAT_SEND", "안녕하세요 😀");
        Message fromA = a.expect("CHAT_MESSAGE");
        check(fromA.fields().subList(0, 3).equals(List.of(room1, "정윤", "안녕하세요 😀")) && isUuid(fromA.field(3)),
                "보낸 사람 포함 수신(한글·이모지, messageId는 UUID)");
        check(b.expect("CHAT_MESSAGE").fields().equals(fromA.fields()), "같은 방 수신");
        c.expectSilence();
        check(true, "다른 방에는 전달되지 않음");
        c.send("CHAT_SEND", "방2 메시지");
        c.expect("CHAT_MESSAGE");
        a.expectSilence();
        b.expectSilence();
        check(true, "방2 메시지가 방1로 새지 않음");

        // 검증 실패: ERROR만 받고 상태는 그대로
        a.send("CHAT_SEND", "   ");
        a.expectError("INVALID_MESSAGE", "빈 메시지 거부");
        a.send("ROOM_JOIN", room2);
        a.expectError("INVALID_ROOM", "방에 있을 때 입장 거부");
        a.send("ROOM_CREATE", "방3");
        a.expectError("INVALID_ROOM", "방에 있을 때 생성 거부");
        Client guest = new Client(port);
        guest.send("HELLO", "게스트");
        guest.expect("WELCOME");
        guest.expect("ROOMS");
        guest.send("CHAT_SEND", "방 없음");
        guest.expectError("NOT_IN_ROOM", "방 밖 채팅 거부");
        guest.send("ROOM_LEAVE");
        guest.expectError("NOT_IN_ROOM", "방 밖 퇴장 거부");
        guest.send("ROOM_JOIN", "r999");
        guest.expectError("ROOM_NOT_FOUND", "없는 방 입장 거부");
        guest.send("BOGUS");
        guest.expectError("UNSUPPORTED", "알 수 없는 요청");
        guest.send("ROOM_LIST");
        check(guest.expect("ROOMS").fields().size() == 6, "ROOM_LIST 응답");
        guest.close();
        a.expectSilence();

        // B 퇴장: ROOM_LEFT → ROOMS, 남은 참가자 SYSTEM → ROOM_USERS
        b.send("ROOM_LEAVE");
        b.expect("ROOM_LEFT");
        check(b.expect("ROOMS").fields().equals(List.of(room1, "방1", "1", room2, "방2", "1")), "퇴장 후 ROOMS");
        a.expect("SYSTEM");
        check(a.expect("ROOM_USERS").fields().equals(List.of(room1, "정윤")), "퇴장 후 ROOM_USERS");
        a.expect("ROOMS");
        c.expect("ROOMS");

        // 방 전환(LEAVE 후 JOIN)
        b.send("ROOM_JOIN", room2);
        b.expect("ROOM_JOINED");
        check(b.expect("ROOM_USERS").fields().equals(List.of(room2, "민수", "지원")), "방 전환 후 ROOM_USERS");
        b.expect("SYSTEM");
        b.expect("ROOMS");
        c.expect("ROOM_USERS");
        c.expect("SYSTEM");
        c.expect("ROOMS");
        a.expect("ROOMS");

        // A 비정상 종료: 방1은 비어도 삭제되지 않고 인원만 0으로 반영(3주차: 빈 방 유지 정책)
        a.close();
        List<String> afterClose = List.of(room1, "방1", "0", room2, "방2", "2");
        check(b.expect("ROOMS").fields().equals(afterClose), "접속 종료 반영(빈 방 유지, 인원 0)");
        check(c.expect("ROOMS").fields().equals(afterClose), "방 안의 사용자에게도 반영");

        // C 종료: 남은 B에게 SYSTEM → ROOM_USERS → ROOMS
        c.close();
        b.expect("SYSTEM");
        check(b.expect("ROOM_USERS").fields().equals(List.of(room2, "지원")), "접속 종료 후 ROOM_USERS");
        b.expect("ROOMS");

        // 닉네임 재사용
        Client again = new Client(port);
        again.send("HELLO", "정윤");
        check(again.expect("WELCOME").field(0).equals("정윤"), "접속 종료 후 닉네임 재사용");

        slowClientCheck(port);
        concurrentConnectChecks(port);
        malformedFrameChecks(port);
        serverRestartChecks();
        whisperChecks(port);
        chatReplyChecks(port);
        typingChecks(port);
        gameBasicChecks(port);
        gameThreePlayerChecks(port);
        gameLateJoinerChecks(port);
        gameLeaveDuringGameChecks(port);
        gameDepartedPlayerSilentChecks(port);
        gameFullEmoticonChecks(port);
        gameTimeoutChecks();
        todoBasicChecks(port);
        todoPermissionAndValidationChecks(port);
        todoConflictAndDedupChecks(port);
        scheduleChecks(port);
        emptyRoomPersistsChecks(port);
        todoScheduleMissingFieldChecks(port);
        todoScheduleReviewFixChecks(port);

        System.out.println("\n통과 " + passed + "건");
        server.stop();
    }

    private static final List<String> EMOTICON_IDS =
            List.of("E01", "E02", "E03", "E04", "E05", "E06", "E07", "E08");

    /** 귓속말: 보낸 사람·받는 사람만 수신, 제3자·다른 방 미수신, 입력 검증. */
    private static void whisperChecks(int port) throws Exception {
        Client a = new Client(port); a.hello("귓속-가");
        a.send("ROOM_CREATE", "귓속방");
        String room = a.expect("ROOM_JOINED").field(0);
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");

        Client b = new Client(port); b.hello("귓속-나");
        b.send("ROOM_JOIN", room);
        b.expect("ROOM_JOINED"); b.expect("ROOM_USERS"); b.expect("SYSTEM"); b.expect("ROOMS");
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");

        Client c = new Client(port); c.hello("귓속-다");
        c.send("ROOM_CREATE", "다른방");
        c.expect("ROOM_JOINED"); c.expect("ROOM_USERS"); c.expect("SYSTEM"); c.expect("ROOMS");
        a.expect("ROOMS"); b.expect("ROOMS");

        // 방 밖에서 귓속말 거부
        Client guest = new Client(port); guest.hello("귓속-게스트");
        guest.send("WHISPER_SEND", "귓속-가", "안 들려요");
        guest.expectError("NOT_IN_ROOM", "방 밖 귓속말 거부");

        // 본문 검증
        a.send("WHISPER_SEND", "귓속-나", "   ");
        a.expectError("INVALID_MESSAGE", "빈 귓속말 거부");

        // 대상 검증: 자기 자신, 같은 방에 없는 사람
        a.send("WHISPER_SEND", "귓속-가", "나한테?");
        a.expectError("INVALID_TARGET", "자기 자신 귓속말 거부");
        a.send("WHISPER_SEND", "귓속-다", "다른 방인데");
        a.expectError("INVALID_TARGET", "같은 방에 없는 대상 거부");

        // 성공: 보낸 사람·받는 사람만 수신
        a.send("WHISPER_SEND", "귓속-나", "안녕 귓속말");
        Message toA = a.expect("WHISPER_MESSAGE");
        check(toA.fields().equals(List.of(room, "귓속-가", "귓속-나", "안녕 귓속말")), "귓속말 발신자 수신(본문 동일)");
        Message toB = b.expect("WHISPER_MESSAGE");
        check(toB.fields().equals(toA.fields()), "귓속말 수신자 수신");
        c.expectSilence();
        check(true, "다른 방은 귓속말을 받지 않음");
        a.close(); b.close(); c.close(); guest.close();
    }

    /** 4주차: 같은 방의 일반 텍스트 메시지에만 답장. 귓속말·시스템·이모티콘·답장에 또 답장은 제외. */
    private static void chatReplyChecks(int port) throws Exception {
        Client a = new Client(port); a.hello("답장-가");
        a.send("ROOM_CREATE", "답장방");
        String room = a.expect("ROOM_JOINED").field(0);
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");

        Client b = new Client(port); b.hello("답장-나");
        b.send("ROOM_JOIN", room);
        b.expect("ROOM_JOINED"); b.expect("ROOM_USERS"); b.expect("SYSTEM"); b.expect("ROOMS");
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");

        Client c = new Client(port); c.hello("답장-다");
        c.send("ROOM_CREATE", "다른방");
        c.expect("ROOM_JOINED"); c.expect("ROOM_USERS"); c.expect("SYSTEM"); c.expect("ROOMS");
        a.expect("ROOMS"); b.expect("ROOMS");

        a.send("CHAT_SEND", "오늘 저녁에 몇 시쯤 만날까?");
        Message original = a.expect("CHAT_MESSAGE");
        b.expect("CHAT_MESSAGE");
        String originalId = original.field(3);
        check(isUuid(originalId), "일반 메시지 messageId는 UUID");

        // 필드 개수·UUID 오류
        a.send("CHAT_REPLY_SEND", uuid(), room, originalId);
        a.expectError("INVALID_REPLY", "답장 요청 필드 개수 오류 거부");
        a.send("CHAT_REPLY_SEND", "not-a-uuid", room, originalId, "8시 어때요?");
        a.expectError("INVALID_REPLY", "requestId가 UUID 아니면 거부");
        a.send("CHAT_REPLY_SEND", uuid(), room, "not-a-uuid", "8시 어때요?");
        a.expectError("INVALID_REPLY", "원문 번호가 UUID 아니면 거부");

        // 방 불일치·방 밖
        Client guest = new Client(port); guest.hello("답장-게스트");
        guest.send("CHAT_REPLY_SEND", uuid(), room, originalId, "저도 끼워줘요");
        guest.expectError("NOT_IN_ROOM", "방 밖 답장 거부");
        a.send("CHAT_REPLY_SEND", uuid(), "r999", originalId, "다른 방 번호");
        a.expectError("NOT_IN_ROOM", "요청 방과 현재 방이 다르면 거부");

        // 본문 검증
        a.send("CHAT_REPLY_SEND", uuid(), room, originalId, "   ");
        a.expectError("INVALID_MESSAGE", "빈 답장 본문 거부");

        // 원문 없음
        a.send("CHAT_REPLY_SEND", uuid(), room, uuid(), "없는 원문");
        a.expectError("REPLY_TARGET_NOT_FOUND", "존재하지 않는 원문 거부");

        // 성공: 보낸 사람 포함 방 전체 수신, 필드 순서 확인
        String replyRequestId = uuid();
        b.send("CHAT_REPLY_SEND", replyRequestId, room, originalId, "8시 어때요?");
        Message replyToB = b.expect("CHAT_REPLY_MESSAGE");
        Message replyToA = a.expect("CHAT_REPLY_MESSAGE");
        check(replyToB.fields().equals(replyToA.fields()), "답장 발신자·수신자 동일 내용 수신");
        String replyId = replyToB.field(2);
        check(replyToB.fields().equals(List.of(room, replyRequestId, replyId, "답장-나", "8시 어때요?",
                originalId, "답장-가", "오늘 저녁에 몇 시쯤 만날까?")), "답장 메시지 필드 순서");
        check(isUuid(replyId), "답장 messageId도 UUID");
        c.expectSilence();
        check(true, "다른 방은 답장을 받지 않음");

        // 답장에 다시 답장 금지
        a.send("CHAT_REPLY_SEND", uuid(), room, replyId, "답장에 답장");
        a.expectError("INVALID_REPLY_TARGET", "답장에 또 답장하는 것은 거부");

        // requestId 중복 처리: 같은 내용 재전송은 재실행 없이 기존 응답만 재전송, 다른 내용은 거부
        b.send("CHAT_REPLY_SEND", replyRequestId, room, originalId, "8시 어때요?");
        Message replayed = b.expect("CHAT_REPLY_MESSAGE");
        check(replayed.fields().equals(replyToB.fields()), "같은 requestId·내용 재전송은 기존 응답 재전송");
        a.expectSilence();
        check(true, "재전송은 방 전체에 다시 브로드캐스트하지 않음");
        b.send("CHAT_REPLY_SEND", replyRequestId, room, originalId, "다른 내용");
        b.expectError("INVALID_REPLY", "같은 requestId 다른 내용은 거부");

        // requestId 누락 시 오류 마지막 필드는 빈 문자열
        a.send("CHAT_REPLY_SEND", "", room, originalId, "번호 없이");
        Message missingId = a.expect("ERROR");
        check(missingId.field(0).equals("INVALID_REPLY") && missingId.field(2).equals(""),
                "requestId 누락 시 빈 문자열로 응답");

        // 빈 방에서도 원문이 유지되어 답장할 수 있다.
        a.send("ROOM_LEAVE"); a.expect("ROOM_LEFT");
        b.expect("SYSTEM"); b.expect("ROOM_USERS");
        a.expect("ROOMS"); b.expect("ROOMS"); c.expect("ROOMS"); guest.expect("ROOMS");
        b.send("ROOM_LEAVE"); b.expect("ROOM_LEFT");
        a.expect("ROOMS"); b.expect("ROOMS"); c.expect("ROOMS"); guest.expect("ROOMS");
        a.send("ROOM_JOIN", room);
        a.expect("ROOM_JOINED"); a.expect("ROOM_USERS"); a.expect("SYSTEM");
        a.expect("ROOMS"); b.expect("ROOMS"); c.expect("ROOMS"); guest.expect("ROOMS");
        a.send("CHAT_REPLY_SEND", uuid(), room, originalId, "빈 방이었어도 답장 가능");
        check(a.expect("CHAT_REPLY_MESSAGE").field(6).equals("답장-가"), "빈 방을 거쳐도 원문이 유지되어 답장 가능");

        a.close(); b.close(); c.close(); guest.close();
    }

    /** 5주차: 입력 중 표시. 저장·성공 응답 없이 같은 방의 다른 사람에게만 전달하고, 퇴장·연결 종료 시 정리한다. */
    private static void typingChecks(int port) throws Exception {
        Client a = new Client(port); a.hello("입력-가");
        a.send("ROOM_CREATE", "입력방");
        String room = a.expect("ROOM_JOINED").field(0);
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");

        Client b = new Client(port); b.hello("입력-나");
        b.send("ROOM_JOIN", room);
        b.expect("ROOM_JOINED"); b.expect("ROOM_USERS"); b.expect("SYSTEM"); b.expect("ROOMS");
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");

        Client c = new Client(port); c.hello("입력-다");
        c.send("ROOM_CREATE", "다른방");
        c.expect("ROOM_JOINED"); c.expect("ROOM_USERS"); c.expect("SYSTEM"); c.expect("ROOMS");
        a.expect("ROOMS"); b.expect("ROOMS");

        Client guest = new Client(port); guest.hello("입력-게스트");

        // 방 밖·없는 방 번호는 조용히 무시(오류도, 전달도 없음)
        guest.send("TYPING_SET", room, "1");
        a.expectSilence(); b.expectSilence();
        guest.send("CHAT_SEND", "그래도 연결은 살아있음");
        guest.expectError("NOT_IN_ROOM", "무시 이후에도 연결·다른 요청 정상 처리");

        // 성공: 같은 방의 다른 사람에게만 전달, 본인은 받지 않음
        a.send("TYPING_SET", room, "1");
        check(b.expect("TYPING_CHANGED").fields().equals(List.of(room, "입력-가", "1")), "입력 시작은 같은 방의 다른 사람에게 전달");
        a.expectSilence(); c.expectSilence();
        check(true, "본인과 다른 방에는 전달되지 않음");

        // 같은 상태를 다시 보내면 중복 전달하지 않음
        a.send("TYPING_SET", room, "1");
        b.expectSilence();
        check(true, "이미 입력 중이면 같은 신호 재전송 안 함");

        // 잘못된 값·다른 방 번호는 조용히 무시(상태도 그대로 유지)
        a.send("TYPING_SET", room, "2");
        b.expectSilence();
        a.send("TYPING_SET", "r999", "0");
        b.expectSilence();
        check(true, "잘못된 상태값·다른 방 번호는 무시");

        // 종료
        a.send("TYPING_SET", room, "0");
        check(b.expect("TYPING_CHANGED").fields().equals(List.of(room, "입력-가", "0")), "입력 종료 전달");

        // 퇴장하면서 입력 중 상태가 남아있으면 서버가 종료 신호로 정리(SYSTEM/ROOM_USERS보다 먼저)
        a.send("TYPING_SET", room, "1"); b.expect("TYPING_CHANGED");
        a.send("ROOM_LEAVE"); a.expect("ROOM_LEFT");
        check(b.expect("TYPING_CHANGED").fields().equals(List.of(room, "입력-가", "0")), "퇴장 시 입력 중 상태 자동 정리");
        b.expect("SYSTEM"); b.expect("ROOM_USERS");
        a.expect("ROOMS"); b.expect("ROOMS"); c.expect("ROOMS"); guest.expect("ROOMS");

        // 연결이 끊겨도 마찬가지(비정상 종료)
        a.send("ROOM_JOIN", room);
        a.expect("ROOM_JOINED"); a.expect("ROOM_USERS"); a.expect("SYSTEM");
        b.expect("ROOM_USERS"); b.expect("SYSTEM");
        a.expect("ROOMS"); b.expect("ROOMS"); c.expect("ROOMS"); guest.expect("ROOMS");
        a.send("TYPING_SET", room, "1"); b.expect("TYPING_CHANGED");
        a.close();
        check(b.expect("TYPING_CHANGED").fields().equals(List.of(room, "입력-가", "0")), "연결 종료 시에도 입력 중 상태 정리");
        b.expect("SYSTEM"); b.expect("ROOM_USERS");
        b.expect("ROOMS"); c.expect("ROOMS"); guest.expect("ROOMS");

        b.close(); c.close(); guest.close();
    }

    /** gameId 전원이 같은 GAME_STARTED를 받는지 확인하고 gameId를 돌려준다. members는 시작 시점 방 전원. */
    private static String startGame(Client starter, List<Client> members) throws Exception {
        starter.send("GAME_START");
        Message reference = null;
        for (Client m : members) {
            Message started = m.expect("GAME_STARTED");
            if (reference == null) reference = started;
            else check(started.fields().equals(reference.fields()), "GAME_STARTED 참가자 전원 동일 수신");
        }
        check(reference.field(1).equals(starter.nickname), "GAME_STARTED 시작자 확인");
        return reference.field(0);
    }

    /** 마지막 선택이 아닌 GAME_CHOOSE: members(현재 방 전체 접속자) 전원의 GAME_CHOSEN만 확인한다. */
    private static void choose(Client chooser, String gameId, String choice, List<Client> members) throws Exception {
        chooser.send("GAME_CHOOSE", gameId, choice);
        for (Client m : members) {
            Message chosen = m.expect("GAME_CHOSEN");
            check(chosen.field(0).equals(gameId) && chosen.field(1).equals(chooser.nickname), "GAME_CHOSEN 브로드캐스트");
        }
    }

    /** 판정을 발생시키는 마지막 GAME_CHOOSE: GAME_CHOSEN 이후 members 전원의 동일한 GAME_RESULT까지 확인한다. */
    private static Message chooseLast(Client chooser, String gameId, String choice, List<Client> members) throws Exception {
        chooser.send("GAME_CHOOSE", gameId, choice);
        for (Client m : members) {
            Message chosen = m.expect("GAME_CHOSEN");
            check(chosen.field(0).equals(gameId) && chosen.field(1).equals(chooser.nickname), "GAME_CHOSEN 브로드캐스트");
        }
        Message reference = null;
        for (Client m : members) {
            Message result = m.expect("GAME_RESULT");
            if (reference == null) reference = result;
            else check(result.fields().equals(reference.fields()), "GAME_RESULT 전원 동일 수신");
        }
        return reference;
    }

    private static int winnerCount(Message result) {
        return Integer.parseInt(result.field(2 + 2 * Integer.parseInt(result.field(1))));
    }

    private static List<String> winners(Message result) {
        int from = 2 + 2 * Integer.parseInt(result.field(1)) + 1;
        return result.fields().subList(from, result.fields().size());
    }

    /** 시작 거부, 진행 중 재시작 거부, 선택 오류, 무승부·승리 판정과 이모티콘 지급·전송까지 2인 기준으로 검증한다. */
    private static void gameBasicChecks(int port) throws Exception {
        Client a = new Client(port); a.hello("게임-가");
        a.send("ROOM_CREATE", "게임방");
        String room = a.expect("ROOM_JOINED").field(0);
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");

        a.send("GAME_START");
        a.expectError("NOT_ENOUGH_PLAYERS", "혼자 있을 때 게임 시작 거부");

        Client b = new Client(port); b.hello("게임-나");
        List<Client> both = List.of(a, b);
        b.send("ROOM_JOIN", room);
        b.expect("ROOM_JOINED"); b.expect("ROOM_USERS"); b.expect("SYSTEM"); b.expect("ROOMS");
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");

        a.send("EMOTICON_SEND", "E01");
        a.expectError("EMOTICON_NOT_OWNED", "미보유 이모티콘 송신 거부");
        a.send("EMOTICON_SEND", "X99");
        a.expectError("INVALID_EMOTICON", "없는 이모티콘 ID 거부");
        a.send("EMOTICON_SEND"); // id 필드 누락
        a.expectError("INVALID_EMOTICON", "이모티콘 ID 누락 요청 거부(연결 유지)");
        a.send("ROOM_LIST");
        check(!a.expect("ROOMS").fields().isEmpty(), "이모티콘 ID 누락 후에도 연결·요청 처리 유지");
        a.send("EMOTICON_LIST");
        check(a.expect("EMOTICON_OWNED").fields().isEmpty(), "최초 보유 목록 0개");

        String gameId = startGame(a, both);

        b.send("GAME_START");
        b.expectError("GAME_BUSY", "진행 중 재시작 거부");

        a.send("GAME_CHOOSE", "없는판", "ROCK");
        a.expectError("GAME_NOT_FOUND", "없는 gameId 선택 거부");
        a.send("GAME_CHOOSE", gameId, "총");
        a.expectError("INVALID_CHOICE", "잘못된 선택값 거부");
        a.send("GAME_CHOOSE", gameId); // choice 필드 누락
        a.expectError("INVALID_CHOICE", "선택값 누락 요청 거부(연결·참가 상태 유지)");

        choose(a, gameId, "ROCK", both);
        a.send("GAME_CHOOSE", gameId, "PAPER");
        a.expectError("ALREADY_CHOSEN", "이미 선택한 참가자 거부");
        Message draw = chooseLast(b, gameId, "ROCK", both);
        check(draw.field(1).equals("2") && winnerCount(draw) == 0, "같은 선택 전원 무승부(M=0)");
        a.expectSilence(); check(true, "무승부 보상 없음");

        gameId = startGame(a, both);
        choose(a, gameId, "ROCK", both);
        Message result = chooseLast(b, gameId, "SCISSORS", both);
        check(winnerCount(result) == 1 && winners(result).equals(List.of("게임-가")), "ROCK이 SCISSORS를 이김(승자 1명)");
        Message granted = a.expect("EMOTICON_GRANTED");
        check(granted.field(0).equals(gameId) && EMOTICON_IDS.contains(granted.field(1)), "승자에게 이모티콘 지급");
        b.expectSilence(); check(true, "패자 보상 없음");

        a.send("EMOTICON_LIST");
        check(a.expect("EMOTICON_OWNED").fields().equals(List.of(granted.field(1))), "보유 목록에 반영");

        a.send("EMOTICON_SEND", granted.field(1));
        Message sentA = a.expect("EMOTICON_MESSAGE");
        check(sentA.fields().equals(List.of(room, "게임-가", granted.field(1))), "보유 이모티콘 전송(보낸 사람 포함)");
        check(b.expect("EMOTICON_MESSAGE").fields().equals(sentA.fields()), "같은 방 전체 수신");

        a.close(); b.close();
    }

    /** 3명 방에서 두 종류 중 여러 명 승자·1명만 승자·세 종류 무승부를 검증한다. */
    private static void gameThreePlayerChecks(int port) throws Exception {
        Client a = new Client(port); a.hello("셋-가");
        a.send("ROOM_CREATE", "셋방");
        String room = a.expect("ROOM_JOINED").field(0);
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");
        Client b = new Client(port); b.hello("셋-나");
        b.send("ROOM_JOIN", room);
        b.expect("ROOM_JOINED"); b.expect("ROOM_USERS"); b.expect("SYSTEM"); b.expect("ROOMS");
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");
        Client c = new Client(port); c.hello("셋-다");
        c.send("ROOM_JOIN", room);
        c.expect("ROOM_JOINED"); c.expect("ROOM_USERS"); c.expect("SYSTEM"); c.expect("ROOMS");
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");
        b.expect("ROOM_USERS"); b.expect("SYSTEM"); b.expect("ROOMS");
        List<Client> all = List.of(a, b, c);

        String gameId = startGame(a, all);
        choose(a, gameId, "ROCK", all);
        choose(b, gameId, "ROCK", all);
        Message multi = chooseLast(c, gameId, "SCISSORS", all);
        check(winnerCount(multi) == 2 && Set.copyOf(winners(multi)).equals(Set.of("셋-가", "셋-나")),
                "3명 중 두 종류에서 승자 여러 명");
        a.expect("EMOTICON_GRANTED"); b.expect("EMOTICON_GRANTED"); c.expectSilence();
        check(true, "다승자 각각 보상, 패자 없음");

        gameId = startGame(a, all);
        choose(a, gameId, "ROCK", all);
        choose(b, gameId, "SCISSORS", all);
        Message single = chooseLast(c, gameId, "SCISSORS", all);
        check(winnerCount(single) == 1 && winners(single).equals(List.of("셋-가")), "3명 중 승자 1명");
        a.expect("EMOTICON_GRANTED"); b.expectSilence(); c.expectSilence();
        check(true, "단독 승자만 보상");

        gameId = startGame(a, all);
        choose(a, gameId, "ROCK", all);
        choose(b, gameId, "PAPER", all);
        Message threeWay = chooseLast(c, gameId, "SCISSORS", all);
        check(winnerCount(threeWay) == 0, "세 종류 전원 다름 → 무승부");
        a.expectSilence(); b.expectSilence(); c.expectSilence();
        check(true, "세 종류 무승부 보상 없음");

        a.close(); b.close(); c.close();
    }

    /** 중도 입장자는 GAME_STARTED 없이 결과만 받고, GAME_CHOOSE는 거부된다. */
    private static void gameLateJoinerChecks(int port) throws Exception {
        Client a = new Client(port); a.hello("중도-가");
        a.send("ROOM_CREATE", "중도방");
        String room = a.expect("ROOM_JOINED").field(0);
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");
        Client b = new Client(port); b.hello("중도-나");
        b.send("ROOM_JOIN", room);
        b.expect("ROOM_JOINED"); b.expect("ROOM_USERS"); b.expect("SYSTEM"); b.expect("ROOMS");
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");

        String gameId = startGame(a, List.of(a, b));

        Client d = new Client(port); d.hello("중도-다");
        d.send("ROOM_JOIN", room);
        d.expect("ROOM_JOINED"); d.expect("ROOM_USERS"); d.expect("SYSTEM"); d.expect("ROOMS");
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");
        b.expect("ROOM_USERS"); b.expect("SYSTEM"); b.expect("ROOMS");

        d.send("GAME_CHOOSE", gameId, "ROCK");
        d.expectError("GAME_NOT_FOUND", "중도 입장자는 참가자가 아님");

        List<Client> roomAll = List.of(a, b, d);
        choose(a, gameId, "ROCK", roomAll);
        Message result = chooseLast(b, gameId, "SCISSORS", roomAll); // d도 동일 GAME_RESULT 수신(위에서 확인)
        check(winners(result).equals(List.of("중도-가")), "중도 입장자가 있어도 판정은 정상");
        a.expect("EMOTICON_GRANTED");
        b.expectSilence(); d.expectSilence();

        a.close(); b.close(); d.close();
    }

    /** 참가자 퇴장 시 남은 인원이 2명 이상이면 즉시 판정, 2명 미만이면 PLAYERS_LEFT로 취소한다. */
    private static void gameLeaveDuringGameChecks(int port) throws Exception {
        Client a = new Client(port); a.hello("퇴장-가");
        a.send("ROOM_CREATE", "퇴장방");
        String room = a.expect("ROOM_JOINED").field(0);
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");
        Client b = new Client(port); b.hello("퇴장-나");
        b.send("ROOM_JOIN", room);
        b.expect("ROOM_JOINED"); b.expect("ROOM_USERS"); b.expect("SYSTEM"); b.expect("ROOMS");
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");
        Client c = new Client(port); c.hello("퇴장-다");
        c.send("ROOM_JOIN", room);
        c.expect("ROOM_JOINED"); c.expect("ROOM_USERS"); c.expect("SYSTEM"); c.expect("ROOMS");
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");
        b.expect("ROOM_USERS"); b.expect("SYSTEM"); b.expect("ROOMS");

        // a, c가 먼저 선택, b는 선택 전 퇴장 → 남은 참가자(a, c)가 모두 선택한 상태이므로 즉시 판정
        String gameId = startGame(a, List.of(a, b, c));
        choose(a, gameId, "ROCK", List.of(a, b, c));
        choose(c, gameId, "SCISSORS", List.of(a, b, c));
        b.send("ROOM_LEAVE");
        b.expect("ROOM_LEFT");
        Message result = null;
        for (Client m : List.of(a, c)) {
            Message r = m.expect("GAME_RESULT");
            if (result == null) result = r; else check(r.fields().equals(result.fields()), "퇴장 후 판정 동일 수신");
        }
        check(winners(result).equals(List.of("퇴장-가")), "참가자 퇴장 후 남은 인원(선택 완료)으로 즉시 판정");
        a.expect("EMOTICON_GRANTED");
        // c는 보상이 없으므로 다음 메시지가 바로 SYSTEM이어야 한다(아니면 아래 expect가 실패한다).
        for (Client m : List.of(a, c)) { m.expect("SYSTEM"); m.expect("ROOM_USERS"); }
        check(true, "패자에게 보상 없음");
        a.expect("ROOMS"); c.expect("ROOMS"); b.expect("ROOMS");

        // 남은 a, c로 새 게임 시작 후 c가 선택 전 퇴장 → 참가자 1명으로 PLAYERS_LEFT 취소
        String gameId2 = startGame(a, List.of(a, c));
        c.send("ROOM_LEAVE");
        c.expect("ROOM_LEFT");
        Message canceled = a.expect("GAME_CANCELED");
        check(canceled.field(0).equals(gameId2) && canceled.field(1).equals("PLAYERS_LEFT"), "참가자 2명 미만 → PLAYERS_LEFT");
        a.expect("SYSTEM"); a.expect("ROOM_USERS");
        a.expect("ROOMS"); c.expect("ROOMS");
        a.expectSilence(); check(true, "취소된 게임은 보상 없음");

        a.close(); b.close(); c.close();
    }

    /** 참가자가 충분히 남아 게임이 계속되는 동안, 먼저 퇴장한 사람에게는 이후 게임 이벤트가 가지 않는다. */
    private static void gameDepartedPlayerSilentChecks(int port) throws Exception {
        Client a = new Client(port); a.hello("이탈-가");
        a.send("ROOM_CREATE", "이탈방");
        String room = a.expect("ROOM_JOINED").field(0);
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");
        Client e = new Client(port); e.hello("이탈-나");
        e.send("ROOM_JOIN", room);
        e.expect("ROOM_JOINED"); e.expect("ROOM_USERS"); e.expect("SYSTEM"); e.expect("ROOMS");
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");
        Client f = new Client(port); f.hello("이탈-다");
        f.send("ROOM_JOIN", room);
        f.expect("ROOM_JOINED"); f.expect("ROOM_USERS"); f.expect("SYSTEM"); f.expect("ROOMS");
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");
        e.expect("ROOM_USERS"); e.expect("SYSTEM"); e.expect("ROOMS");

        String gameId = startGame(a, List.of(a, e, f));

        // 아무도 선택하기 전에 e가 퇴장: 남은 참가자(a, f)는 2명이라 게임이 계속된다.
        e.send("ROOM_LEAVE");
        e.expect("ROOM_LEFT");
        for (Client m : List.of(a, f)) { m.expect("SYSTEM"); m.expect("ROOM_USERS"); }
        a.expect("ROOMS"); f.expect("ROOMS"); e.expect("ROOMS");

        choose(a, gameId, "ROCK", List.of(a, f));
        Message result = chooseLast(f, gameId, "SCISSORS", List.of(a, f));
        check(winners(result).equals(List.of("이탈-가")), "남은 두 참가자로 게임이 정상 종료");
        a.expect("EMOTICON_GRANTED"); f.expectSilence();
        e.expectSilence(); check(true, "방을 나간 사람에게는 이후 게임 이벤트가 가지 않음");

        a.close(); e.close(); f.close();
    }

    /** 승자당 한 번, 미보유 중 무작위 1개, 8개 모두 보유하면 더 이상 지급하지 않는다. */
    private static void gameFullEmoticonChecks(int port) throws Exception {
        Client winner = new Client(port); winner.hello("모음-가");
        winner.send("ROOM_CREATE", "모음방");
        String room = winner.expect("ROOM_JOINED").field(0);
        winner.expect("ROOM_USERS"); winner.expect("SYSTEM"); winner.expect("ROOMS");
        Client loser = new Client(port); loser.hello("모음-나");
        loser.send("ROOM_JOIN", room);
        loser.expect("ROOM_JOINED"); loser.expect("ROOM_USERS"); loser.expect("SYSTEM"); loser.expect("ROOMS");
        winner.expect("ROOM_USERS"); winner.expect("SYSTEM"); winner.expect("ROOMS");
        List<Client> both = List.of(winner, loser);

        Set<String> collected = new java.util.LinkedHashSet<>();
        for (int i = 0; i < EMOTICON_IDS.size(); i++) {
            String gameId = startGame(winner, both);
            choose(winner, gameId, "ROCK", both);
            chooseLast(loser, gameId, "SCISSORS", both);
            Message granted = winner.expect("EMOTICON_GRANTED");
            check(collected.add(granted.field(1)), "매번 아직 없는 이모티콘을 지급(" + (i + 1) + "회차)");
            loser.expectSilence();
        }
        check(collected.equals(Set.copyOf(EMOTICON_IDS)), "8종 전부 보유");
        winner.send("EMOTICON_LIST");
        List<String> sorted = new ArrayList<>(EMOTICON_IDS);
        Collections.sort(sorted);
        check(winner.expect("EMOTICON_OWNED").fields().equals(sorted), "보유 목록 8개 오름차순");

        String gameId = startGame(winner, both);
        choose(winner, gameId, "ROCK", both);
        chooseLast(loser, gameId, "SCISSORS", both);
        winner.expectSilence(); check(true, "8개 모두 보유하면 승리해도 추가 지급 없음");
        loser.expectSilence();

        winner.close(); loser.close();
    }

    /** 선택 제한 시간(짧게 설정)이 지나면 미선택자를 제외하고 판정하거나, 2명 미만이면 TIMEOUT으로 취소한다. */
    private static void gameTimeoutChecks() throws Exception {
        ChatServer server = new ChatServer(0, 150, new Random());
        Thread thread = new Thread(server::serve); thread.setDaemon(true); thread.start();
        int port = server.port();

        Client a = new Client(port); a.hello("제한-가");
        a.send("ROOM_CREATE", "제한방");
        String room = a.expect("ROOM_JOINED").field(0);
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");
        Client b = new Client(port); b.hello("제한-나");
        b.send("ROOM_JOIN", room);
        b.expect("ROOM_JOINED"); b.expect("ROOM_USERS"); b.expect("SYSTEM"); b.expect("ROOMS");
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");

        // 1명만 선택하고 시간 초과 → TIMEOUT 취소, 보상 없음
        String gameId = startGame(a, List.of(a, b));
        choose(a, gameId, "ROCK", List.of(a, b));
        Message canceled = null;
        for (Client m : List.of(a, b)) {
            Message c = m.expect("GAME_CANCELED");
            if (canceled == null) canceled = c; else check(c.fields().equals(canceled.fields()), "취소 동일 수신");
        }
        check(canceled.field(0).equals(gameId) && canceled.field(1).equals("TIMEOUT"), "1명만 선택 후 시간 초과 → TIMEOUT");
        a.expectSilence(); check(true, "시간 초과 취소에는 보상이 없음");

        // 3명 중 2명 선택 후 시간 초과 → 선택한 둘로 판정
        Client c = new Client(port); c.hello("제한-다");
        c.send("ROOM_JOIN", room);
        c.expect("ROOM_JOINED"); c.expect("ROOM_USERS"); c.expect("SYSTEM"); c.expect("ROOMS");
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");
        b.expect("ROOM_USERS"); b.expect("SYSTEM"); b.expect("ROOMS");
        List<Client> all = List.of(a, b, c);

        gameId = startGame(a, all);
        choose(a, gameId, "ROCK", all);
        choose(b, gameId, "SCISSORS", all);
        Message result = null;
        for (Client m : all) {
            Message r = m.expect("GAME_RESULT");
            if (result == null) result = r; else check(r.fields().equals(result.fields()), "시간 초과 판정 동일 수신");
        }
        check(result.field(1).equals("2") && winners(result).equals(List.of("제한-가")),
                "2명만 선택하고 시간 초과해도 그 둘로 판정");
        a.expect("EMOTICON_GRANTED"); b.expectSilence(); c.expectSilence();

        a.close(); b.close(); c.close();
        server.stop();
    }


    private static int roomCount(Message rooms, String name) {
        List<String> f = rooms.fields();
        for (int i = 0; i + 2 < f.size(); i += 3) {
            if (f.get(i + 1).equals(name)) return Integer.parseInt(f.get(i + 2));
        }
        return -1;
    }

    /** 메시지를 읽지 않는 클라이언트가 있어도 다른 방의 요청 처리가 멈추지 않아야 한다. */
    private static void slowClientCheck(int port) throws Exception {
        Client slow = new Client(port, 1024);
        slow.send("HELLO", "느린사람"); // 이후 수신 메시지를 전혀 읽지 않는다.
        slow.send("ROOM_CREATE", "느린방");
        Thread.sleep(300);

        Client flooder = new Client(port);
        flooder.send("HELLO", "발신자");
        flooder.expect("WELCOME");
        List<String> listed = flooder.expect("ROOMS").fields();
        String slowRoomId = null;
        for (int i = 0; i + 2 < listed.size(); i += 3) {
            if (listed.get(i + 1).equals("느린방")) slowRoomId = listed.get(i);
        }
        check(slowRoomId != null, "느린 클라이언트 방 확인");
        flooder.send("ROOM_JOIN", slowRoomId);
        flooder.expect("ROOM_JOINED");
        flooder.socket.setSoTimeout(0);
        AtomicInteger lastSeq = new AtomicInteger(-1);
        AtomicBoolean ordered = new AtomicBoolean(true);
        Thread drain = new Thread(() -> { // 발신자 본인의 수신 메시지를 비우며 도착 순서를 기록한다.
            try {
                while (true) {
                    Message received = Message.read(flooder.in);
                    if (!received.type().equals("CHAT_MESSAGE")) continue;
                    int seq = Integer.parseInt(received.field(2).substring(0, received.field(2).indexOf(':')));
                    if (seq != lastSeq.get() + 1) ordered.set(false);
                    lastSeq.set(seq);
                }
            } catch (Exception ignored) {
                // 종료
            }
        });
        drain.setDaemon(true);
        drain.start();

        Client other = new Client(port);
        other.send("HELLO", "관찰자");
        other.expect("WELCOME");
        other.expect("ROOMS");
        other.send("ROOM_CREATE", "다른방");
        other.expect("ROOM_JOINED");
        other.expect("ROOM_USERS");
        other.expect("SYSTEM");
        other.expect("ROOMS");

        AtomicBoolean done = new AtomicBoolean(false);
        Thread flood = new Thread(() -> {
            String padding = "x".repeat(900);
            try {
                for (int i = 0; i < 20_000; i++) {
                    flooder.send("CHAT_SEND", i + ":" + padding);
                    if (i % 20 == 19) Thread.sleep(2); // 발신자 본인은 수신을 따라갈 수 있는 속도로 보낸다.
                }
            } catch (Exception ignored) {
                // 서버가 연결을 끊은 경우
            } finally {
                done.set(true);
            }
        });
        flood.setDaemon(true);
        flood.start();

        long worstMillis = 0;
        int probes = 0;
        int newcomers = 0;
        while (!done.get()) {
            long start = System.nanoTime();
            other.send("ROOM_LIST");
            other.expect("ROOMS"); // 2초 안에 응답이 없으면 예외로 실패
            if (probes % 5 == 0) { // 신규 접속·닉네임 등록도 막히지 않아야 한다.
                Client newcomer = new Client(port);
                newcomer.send("HELLO", "신규" + newcomers);
                newcomer.expect("WELCOME");
                newcomer.expect("ROOMS");
                newcomer.close();
                newcomers++;
            }
            worstMillis = Math.max(worstMillis, (System.nanoTime() - start) / 1_000_000);
            probes++;
            Thread.sleep(20);
        }
        flood.join();
        check(probes > 0 && worstMillis < 1000, "느린 연결이 있어도 다른 방 응답 유지(최대 " + worstMillis + "ms, " + probes + "회)");
        check(newcomers > 0, "느린 연결이 있어도 신규 접속 처리(" + newcomers + "회)");
        for (int i = 0; i < 50 && lastSeq.get() != 19_999; i++) Thread.sleep(100);
        check(ordered.get() && lastSeq.get() == 19_999, "대량 전송 중에도 메시지 순서·전달 유지(" + (lastSeq.get() + 1) + "건)");

        // 대기열이 넘친 느린 연결은 서버가 정리한다: 느린방에는 발신자만 남는다.
        int remaining = -1;
        for (int i = 0; i < 50 && remaining != 1; i++) {
            other.send("ROOM_LIST");
            remaining = roomCount(other.expect("ROOMS"), "느린방");
            if (remaining != 1) Thread.sleep(100);
        }
        check(remaining == 1, "응답하지 않는 연결 정리");
        flooder.close();
        other.close();
        slow.close();
    }

    /**
     * 5주차: 동시접속 검증. 서버가 모든 요청을 Hub 하나의 락으로 처리하므로 여러 스레드가 동시에
     * 접속·방 입장을 시도해도 등록·인원수가 정확해야 한다. CountDownLatch로 스레드를 한 번에
     * 풀어 진짜 동시 요청에 가깝게 만든다.
     */
    private static void concurrentConnectChecks(int port) throws Exception {
        int n = 20;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            CountDownLatch connectReady = new CountDownLatch(n);
            CountDownLatch connectGo = new CountDownLatch(1);
            List<Future<Client>> connecting = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                int index = i;
                connecting.add(pool.submit(() -> {
                    Client c = new Client(port);
                    connectReady.countDown();
                    connectGo.await();
                    c.send("HELLO", "동시" + index);
                    c.expect("WELCOME");
                    c.expect("ROOMS");
                    return c;
                }));
            }
            check(connectReady.await(5, TimeUnit.SECONDS), "동시접속 준비 완료");
            connectGo.countDown();
            List<Client> clients = new ArrayList<>();
            for (Future<Client> f : connecting) clients.add(f.get(5, TimeUnit.SECONDS));
            check(clients.size() == n, "동시접속 " + n + "개 전부 등록 성공");

            Client host = clients.get(0);
            host.send("ROOM_CREATE", "동시입장방");
            String room = host.drainUntil("ROOM_JOINED").field(0);

            CountDownLatch joinReady = new CountDownLatch(n - 1);
            CountDownLatch joinGo = new CountDownLatch(1);
            List<Future<Void>> joining = new ArrayList<>();
            for (int i = 1; i < n; i++) {
                Client c = clients.get(i);
                joining.add(pool.submit(() -> {
                    joinReady.countDown();
                    joinGo.await();
                    c.send("ROOM_JOIN", room);
                    return null;
                }));
            }
            check(joinReady.await(5, TimeUnit.SECONDS), "동시 방 입장 준비 완료");
            joinGo.countDown();
            for (Future<Void> f : joining) f.get(5, TimeUnit.SECONDS);
            for (int i = 1; i < n; i++) clients.get(i).drainUntil("ROOM_JOINED");
            check(true, "동시 방 입장 " + (n - 1) + "명 전부 ROOM_JOINED 수신");

            Client observer = new Client(port);
            observer.send("HELLO", "관찰자-동시");
            observer.expect("WELCOME");
            List<String> rooms = observer.expect("ROOMS").fields();
            int count = -1;
            for (int i = 0; i + 2 < rooms.size(); i += 3) {
                if (rooms.get(i).equals(room)) count = Integer.parseInt(rooms.get(i + 2));
            }
            check(count == n, "동시 입장 뒤 최종 인원수 정확(" + count + "/" + n + ")");
            observer.close();
            for (Client c : clients) c.close();
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 5주차: 예외 처리 검증. 프레임 길이·Base64·UTF-8이 깨진 입력을 보내도 서버가 그 연결만
     * 조용히 닫고 다른 연결·서버 자체는 멀쩡해야 한다(Message.read가 IOException으로 바꿔
     * 던지는 것을 Session.run()이 받아 처리하는지 실제로 확인).
     */
    private static void malformedFrameChecks(int port) throws Exception {
        // 프레임 길이가 음수
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 2000);
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            out.writeInt(-1);
            out.flush();
            socket.setSoTimeout(2000);
            try {
                new DataInputStream(socket.getInputStream()).readFully(new byte[1]);
                throw new AssertionError("음수 길이 프레임에도 연결이 안 끊김");
            } catch (java.io.EOFException expected) {
                check(true, "음수 길이 프레임은 연결 종료로 처리");
            }
        }
        // Base64가 아닌 필드 값
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 2000);
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            byte[] bad = "HELLO\t???not-base64???".getBytes(StandardCharsets.UTF_8);
            out.writeInt(bad.length);
            out.write(bad);
            out.flush();
            socket.setSoTimeout(2000);
            try {
                new DataInputStream(socket.getInputStream()).readFully(new byte[1]);
                throw new AssertionError("깨진 Base64 필드에도 연결이 안 끊김");
            } catch (java.io.EOFException expected) {
                check(true, "깨진 Base64 필드는 연결 종료로 처리");
            }
        }
        // 위 두 연결이 끊기는 동안에도 서버는 정상 응답
        Client normal = new Client(port);
        normal.send("HELLO", "예외확인");
        check(normal.expect("WELCOME").field(0).equals("예외확인"), "깨진 프레임을 보낸 연결들과 무관하게 서버는 정상 동작");
        normal.expect("ROOMS");
        normal.close();
    }

    /** 5주차: 서버를 강제 종료하고 같은 포트에서 새로 띄워도 새 접속이 정상 동작하는지 확인한다. */
    private static void serverRestartChecks() throws Exception {
        ChatServer first = new ChatServer(0);
        Thread firstThread = new Thread(first::serve);
        firstThread.setDaemon(true);
        firstThread.start();
        int port = first.port();

        Client before = new Client(port);
        before.send("HELLO", "재시작전");
        check(before.expect("WELCOME").field(0).equals("재시작전"), "재시작 전 접속 정상");
        before.expect("ROOMS");
        before.close();

        first.stop(); // accept 소켓만 닫는다(진행 중인 연결은 각자 I/O 예외로 정리됨).
        Thread.sleep(200);

        ChatServer second = new ChatServer(port);
        Thread secondThread = new Thread(second::serve);
        secondThread.setDaemon(true);
        secondThread.start();
        try {
            Client after = new Client(port);
            after.send("HELLO", "재시작후");
            check(after.expect("WELCOME").field(0).equals("재시작후"), "강제 종료 후 같은 포트로 재시작하면 새 접속 정상");
            after.expect("ROOMS");
            after.send("ROOM_CREATE", "재시작후방");
            check(after.expect("ROOM_JOINED").field(1).equals("재시작후방"), "재시작한 서버는 상태가 비어있는 새 서버(이전 방 기록 없음)");
            after.close();
        } finally {
            second.stop();
        }
    }

    // ---- 3주차: 할 일·일정 ----

    private static String uuid() {
        return UUID.randomUUID().toString();
    }

    /** 할 일 생성·조회·수정·완료·삭제의 정상 흐름과 필드 순서를 확인한다. */
    private static void todoBasicChecks(int port) throws Exception {
        Client a = new Client(port); a.hello("할일-가");
        a.send("ROOM_CREATE", "할일방");
        String room = a.expect("ROOM_JOINED").field(0);
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");
        Client b = new Client(port); b.hello("할일-나");
        b.send("ROOM_JOIN", room);
        b.expect("ROOM_JOINED"); b.expect("ROOM_USERS"); b.expect("SYSTEM"); b.expect("ROOMS");
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");

        // 빈 목록
        a.send("TODO_LIST", room);
        check(a.expect("TODO_LIST_START").fields().equals(List.of(room, "0")), "빈 할 일 목록 시작(count=0)");
        check(a.expect("TODO_LIST_END").field(0).equals(room), "빈 할 일 목록 종료");

        // 생성: 요청자 포함 방 전체에 TODO_CREATED(roomId, requestId, T)
        String requestId = uuid();
        a.send("TODO_CREATE", requestId, room, "장보기", "정윤", "우유 사오자", "할일-나", "2026-12-01", "18:00");
        Message created = a.expect("TODO_CREATED");
        check(created.field(0).equals(room) && created.field(1).equals(requestId), "TODO_CREATED roomId·requestId");
        String todoId = created.field(2);
        check(created.fields().subList(2, 12).equals(
                        List.of(todoId, "1", "장보기", "할일-가", "할일-나", "2026-12-01", "18:00", "0", "정윤", "우유 사오자")),
                "TODO_CREATED 필드 순서(T, revision=1)");
        check(b.expect("TODO_CREATED").fields().equals(created.fields()), "같은 방 전체에 동일 내용 수신(보낸 사람 포함)");

        // 조회: 방금 만든 항목 1건
        a.send("TODO_LIST", room);
        check(a.expect("TODO_LIST_START").field(1).equals("1"), "목록 조회 count=1");
        check(a.expect("TODO_ITEM").fields().equals(created.fields().subList(2, 12)), "TODO_ITEM 필드가 생성 응답과 동일");
        a.expect("TODO_LIST_END");

        // 수정: 작성자가 제목·마감일 변경(담당자는 그대로)
        String editId = uuid();
        a.send("TODO_EDIT", editId, todoId, "1", "장보기(마감 변경)", "할일-나", "2026-12-02", "09:00");
        Message edited = a.expect("TODO_EDITED");
        check(edited.field(1).equals(editId) && edited.field(3).equals("2")
                        && edited.field(4).equals("장보기(마감 변경)") && edited.field(11).equals("우유 사오자"),
                "TODO_EDITED 반영 및 revision 증가(원문은 그대로)");
        check(b.expect("TODO_EDITED").fields().equals(edited.fields()), "수정도 방 전체에 전달");

        // 완료 처리: 담당자(할일-나)가 완료로 변경
        String completeId = uuid();
        b.send("TODO_COMPLETE", completeId, todoId, "2", "1");
        Message completed = b.expect("TODO_COMPLETED");
        check(completed.fields().equals(List.of(room, completeId, todoId, "3", "1")), "TODO_COMPLETED(담당자 완료 처리)");
        a.expect("TODO_COMPLETED");

        // 삭제: 작성자만 가능, 삭제 후 TODO_NOT_FOUND
        String deleteId = uuid();
        a.send("TODO_DELETE", deleteId, todoId, "3");
        check(a.expect("TODO_DELETED").fields().equals(List.of(room, deleteId, todoId)), "TODO_DELETED");
        b.expect("TODO_DELETED");
        a.send("TODO_LIST", room);
        check(a.expect("TODO_LIST_START").field(1).equals("0"), "삭제 후 목록 0건");
        a.expect("TODO_LIST_END");
        a.send("TODO_EDIT", uuid(), todoId, "3", "다시 수정", "", "", "");
        a.expectError("TODO_NOT_FOUND", "삭제된 항목 재수정 거부");

        a.close(); b.close();
    }

    /** 권한(작성자·담당자)과 입력 검증을 확인한다. */
    private static void todoPermissionAndValidationChecks(int port) throws Exception {
        Client a = new Client(port); a.hello("검증-가");
        a.send("ROOM_CREATE", "검증방");
        String room = a.expect("ROOM_JOINED").field(0);
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");
        Client b = new Client(port); b.hello("검증-나");
        b.send("ROOM_JOIN", room);
        b.expect("ROOM_JOINED"); b.expect("ROOM_USERS"); b.expect("SYSTEM"); b.expect("ROOMS");
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");

        // 입력 검증: 빈 제목, 담당자가 방에 없는 사람, 날짜 없이 시간만, 잘못된 날짜 형식
        a.send("TODO_CREATE", uuid(), room, "", "검증-가", "본문", "", "", "");
        a.expectError("INVALID_TODO", "빈 제목 거부");
        a.send("TODO_CREATE", uuid(), room, "제목", "검증-가", "본문", "없는사람", "", "");
        a.expectError("INVALID_TODO", "방에 없는 담당자 거부");
        a.send("TODO_CREATE", uuid(), room, "제목", "검증-가", "본문", "", "", "09:00");
        a.expectError("INVALID_TODO", "날짜 없이 시간만 지정 거부");
        a.send("TODO_CREATE", uuid(), room, "제목", "검증-가", "본문", "", "2026-13-01", "");
        a.expectError("INVALID_TODO", "존재하지 않는 날짜 거부");
        a.send("TODO_CREATE", uuid(), room, "제목", "검증-가", "", "", "", "");
        a.expectError("INVALID_TODO", "빈 원문 사본 거부");

        // 정상 생성(담당자 없음) 후 권한 검증
        String requestId = uuid();
        a.send("TODO_CREATE", requestId, room, "권한 확인용", "검증-가", "본문", "", "", "");
        Message created = a.expect("TODO_CREATED");
        b.expect("TODO_CREATED");
        String todoId = created.field(2);

        // 작성자가 아닌 사람의 수정·삭제 거부
        b.send("TODO_EDIT", uuid(), todoId, "1", "남이 수정", "", "", "");
        b.expectError("FORBIDDEN", "작성자 아닌 사람의 수정 거부");
        b.send("TODO_DELETE", uuid(), todoId, "1");
        b.expectError("FORBIDDEN", "작성자 아닌 사람의 삭제 거부");
        // 담당자도 아니고 작성자도 아닌 사람의 완료 처리 거부
        b.send("TODO_COMPLETE", uuid(), todoId, "1", "1");
        b.expectError("FORBIDDEN", "작성자·담당자가 아닌 사람의 완료 처리 거부");

        a.close(); b.close();
    }

    /** expectedRevision 충돌(CONFLICT)과 requestId 중복 처리를 확인한다. */
    private static void todoConflictAndDedupChecks(int port) throws Exception {
        Client a = new Client(port); a.hello("충돌-가");
        a.send("ROOM_CREATE", "충돌방");
        String room = a.expect("ROOM_JOINED").field(0);
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");

        String createId = uuid();
        a.send("TODO_CREATE", createId, room, "원본 제목", "충돌-가", "본문", "", "", "");
        String todoId = a.expect("TODO_CREATED").field(2);

        // 오래된 revision으로 수정 시도 → CONFLICT
        a.send("TODO_EDIT", uuid(), todoId, "0", "충돌 수정", "", "", "");
        a.expectError("CONFLICT", "오래된 revision으로 수정 거부");

        // 같은 requestId, 같은 내용으로 다시 보내면 재실행 없이 같은 응답을 재전송
        a.send("TODO_CREATE", createId, room, "원본 제목", "충돌-가", "본문", "", "", "");
        Message replay = a.expect("TODO_CREATED");
        check(replay.field(2).equals(todoId), "같은 requestId·내용 재전송은 새로 만들지 않고 같은 응답 재전송");
        a.send("TODO_LIST", room);
        check(a.expect("TODO_LIST_START").field(1).equals("1"), "중복 생성 요청으로 두 번째 항목이 생기지 않음");
        a.expect("TODO_ITEM"); a.expect("TODO_LIST_END");

        // 같은 requestId, 다른 내용 → INVALID_TODO(최초 기록은 유지)
        a.send("TODO_CREATE", createId, room, "다른 제목", "충돌-가", "본문", "", "", "");
        a.expectError("INVALID_TODO", "같은 requestId 다른 내용은 거부");

        // requestId 누락 → 세 번째 필드는 빈 문자열
        a.send("TODO_CREATE", "", room, "제목", "충돌-가", "본문", "", "", "");
        Message missing = a.expect("ERROR");
        check(missing.field(0).equals("INVALID_TODO") && missing.field(2).isEmpty(), "requestId 누락 시 세 번째 필드 빈 문자열");

        a.close();
    }

    /** 일정 생성·조회(날짜 필터)·수정·삭제와 메모 줄바꿈 허용을 확인한다. */
    private static void scheduleChecks(int port) throws Exception {
        Client a = new Client(port); a.hello("일정-가");
        a.send("ROOM_CREATE", "일정방");
        String room = a.expect("ROOM_JOINED").field(0);
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");
        Client b = new Client(port); b.hello("일정-나");
        b.send("ROOM_JOIN", room);
        b.expect("ROOM_JOINED"); b.expect("ROOM_USERS"); b.expect("SYSTEM"); b.expect("ROOMS");
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");

        a.send("SCHEDULE_CREATE", uuid(), room, "", "약속", "10:00", "메모");
        a.expectError("INVALID_SCHEDULE", "날짜 없는 일정 거부");
        a.send("SCHEDULE_CREATE", uuid(), room, "2026-12-25", "", "", "");
        a.expectError("INVALID_SCHEDULE", "빈 제목 거부");
        a.send("SCHEDULE_CREATE", uuid(), room, "2026-12-25", "약속", "25:00", "");
        a.expectError("INVALID_SCHEDULE", "잘못된 시간 형식 거부");

        String requestId1 = uuid();
        a.send("SCHEDULE_CREATE", requestId1, room, "2026-12-25", "크리스마스 모임", "19:00", "선물 준비하기\n케이크도");
        Message created1 = a.expect("SCHEDULE_CREATED");
        check(created1.fields().subList(2, 9).equals(
                        List.of(created1.field(2), "1", "2026-12-25", "크리스마스 모임", "19:00", "선물 준비하기\n케이크도", "일정-가")),
                "SCHEDULE_CREATED 필드 순서(메모 줄바꿈 보존)");
        check(b.expect("SCHEDULE_CREATED").fields().equals(created1.fields()), "일정도 방 전체 전달");

        String requestId2 = uuid();
        a.send("SCHEDULE_CREATE", requestId2, room, "2026-12-31", "연말 정리", "", "");
        Message created2 = a.expect("SCHEDULE_CREATED");
        b.expect("SCHEDULE_CREATED");

        // 날짜 필터 조회
        a.send("SCHEDULE_LIST", room, "2026-12-25");
        check(a.expect("SCHEDULE_LIST_START").field(1).equals("1"), "날짜 필터 조회 count=1");
        check(a.expect("SCHEDULE_ITEM").fields().equals(created1.fields().subList(2, 9)), "필터된 일정만 수신");
        a.expect("SCHEDULE_LIST_END");

        // 전체 조회(빈 문자열)
        a.send("SCHEDULE_LIST", room, "");
        check(a.expect("SCHEDULE_LIST_START").field(1).equals("2"), "전체 조회 count=2");
        a.expect("SCHEDULE_ITEM"); a.expect("SCHEDULE_ITEM"); a.expect("SCHEDULE_LIST_END");

        // 작성자가 아닌 사람의 수정·삭제 거부
        String scheduleId = created2.field(2);
        b.send("SCHEDULE_EDIT", uuid(), scheduleId, "1", "2026-12-31", "남이 수정", "", "");
        b.expectError("FORBIDDEN", "작성자 아닌 사람의 일정 수정 거부");

        // 수정 후 삭제
        String editId = uuid();
        a.send("SCHEDULE_EDIT", editId, scheduleId, "1", "2027-01-01", "새해 일정", "", "");
        Message edited = a.expect("SCHEDULE_EDITED");
        check(edited.field(3).equals("2") && edited.field(4).equals("2027-01-01"), "일정 수정 반영");
        b.expect("SCHEDULE_EDITED");
        String deleteId = uuid();
        a.send("SCHEDULE_DELETE", deleteId, scheduleId, "2");
        check(a.expect("SCHEDULE_DELETED").fields().equals(List.of(room, deleteId, scheduleId)), "SCHEDULE_DELETED");
        b.expect("SCHEDULE_DELETED");
        a.send("SCHEDULE_EDIT", uuid(), scheduleId, "2", "2027-01-01", "다시 수정", "", "");
        a.expectError("SCHEDULE_NOT_FOUND", "삭제된 일정 재수정 거부");

        a.close(); b.close();
    }

    /** 빈 방이 삭제되지 않고, 할 일·일정과 담당자 닉네임이 그대로 유지되는지 확인한다. */
    private static void emptyRoomPersistsChecks(int port) throws Exception {
        Client a = new Client(port); a.hello("유지-가");
        a.send("ROOM_CREATE", "유지방");
        String room = a.expect("ROOM_JOINED").field(0);
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");
        Client b = new Client(port); b.hello("유지-나");
        b.send("ROOM_JOIN", room);
        b.expect("ROOM_JOINED"); b.expect("ROOM_USERS"); b.expect("SYSTEM"); b.expect("ROOMS");
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");

        String requestId = uuid();
        a.send("TODO_CREATE", requestId, room, "유지되는 할 일", "유지-가", "본문", "유지-나", "", "");
        Message created = a.expect("TODO_CREATED");
        b.expect("TODO_CREATED");
        String todoId = created.field(2);

        // 담당자(B)가 방을 나가도 저장된 담당자 닉네임은 유지되고, 담당자를 바꾸지 않는 수정은 허용된다.
        b.send("ROOM_LEAVE");
        b.expect("ROOM_LEFT");
        a.expect("SYSTEM"); a.expect("ROOM_USERS"); a.expect("ROOMS"); b.expect("ROOMS");
        String editId = uuid();
        a.send("TODO_EDIT", editId, todoId, "1", "제목만 변경", "유지-나", "", "");
        Message edited = a.expect("TODO_EDITED");
        check(edited.field(6).equals("유지-나"), "퇴장한 담당자의 닉네임은 그대로 유지");

        // 모두 나가 방이 비어도 방은 삭제되지 않는다(로비 목록에 인원 0으로 남음).
        a.send("ROOM_LEAVE");
        a.expect("ROOM_LEFT");
        check(roomCount(a.expect("ROOMS"), "유지방") == 0, "모두 퇴장해도 방은 삭제되지 않고 인원 0으로 남음");

        // 다시 들어가면 기존 할 일이 그대로 보인다.
        Client c = new Client(port); c.hello("유지-다");
        c.send("ROOM_JOIN", room);
        c.expect("ROOM_JOINED"); c.expect("ROOM_USERS"); c.expect("SYSTEM"); c.expect("ROOMS");
        a.expect("ROOMS"); b.expect("ROOMS");
        c.send("TODO_LIST", room);
        check(c.expect("TODO_LIST_START").field(1).equals("1"), "빈 방이었어도 할 일이 그대로 남아있음");
        Message item = c.expect("TODO_ITEM");
        check(item.field(0).equals(todoId) && item.field(2).equals("제목만 변경"), "재입장 후 목록 내용 일치");
        c.expect("TODO_LIST_END");

        // 담당자를 방에 없는 사람으로 새로 지정하려 하면 거부되지만, 바꾸지 않는 수정은 계속 허용된다.
        c.send("TODO_EDIT", uuid(), todoId, "2", "다시 제목 변경", "유지-나", "", "");
        c.expectError("FORBIDDEN", "작성자가 아닌 재입장자는 수정 불가");
        String editId2 = uuid();
        a.send("ROOM_JOIN", room); // 작성자가 다시 들어와서 담당자 변경 시도
        a.expect("ROOM_JOINED"); a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");
        c.expect("ROOM_USERS"); c.expect("SYSTEM"); c.expect("ROOMS");
        b.expect("ROOMS");
        a.send("TODO_EDIT", editId2, todoId, "2", "제목 변경", "모르는사람", "", "");
        a.expectError("INVALID_TODO", "방에 없는 새 담당자로는 변경 불가");

        a.close(); b.close(); c.close();
    }

    /**
     * 2주차 때 팀원이 발견한 "필드 누락 → NPE로 연결 종료" 문제가 3주차 할 일·일정 요청에도 없는지
     * 확인한다. 필드를 정말로 빈 문자열이 아니라 아예 보내지 않는 방식(진짜 누락)으로 재현한다.
     */
    private static void todoScheduleMissingFieldChecks(int port) throws Exception {
        Client a = new Client(port); a.hello("누락-가");
        a.send("ROOM_CREATE", "누락방");
        String room = a.expect("ROOM_JOINED").field(0);
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");

        String id1 = uuid();
        a.send("TODO_CREATE", id1, room); // title·sourceSender·sourceText·assignee·dueDate·dueTime 전부 누락
        Message e1 = a.expect("ERROR");
        check(e1.field(0).equals("INVALID_TODO") && e1.field(2).equals(id1), "TODO_CREATE 필드 대거 누락 시 ERROR(연결 유지)");

        String id2 = uuid();
        a.send("TODO_EDIT", id2, "t1"); // expectedRevision·title·assignee·dueDate·dueTime 누락
        Message e2 = a.expect("ERROR");
        check(e2.field(2).equals(id2), "TODO_EDIT 필드 누락 시 ERROR(연결 유지)");

        String id3 = uuid();
        a.send("TODO_COMPLETE", id3, "t1"); // expectedRevision·done 누락
        Message e3 = a.expect("ERROR");
        check(e3.field(2).equals(id3), "TODO_COMPLETE 필드 누락 시 ERROR(연결 유지)");

        String id4 = uuid();
        a.send("TODO_DELETE", id4); // todoId·expectedRevision 누락
        Message e4 = a.expect("ERROR");
        check(e4.field(0).equals("INVALID_TODO") && e4.field(2).equals(id4), "TODO_DELETE 필드 누락 시 ERROR(연결 유지)");

        a.send("TODO_LIST"); // roomId 누락
        a.expectError("NOT_IN_ROOM", "TODO_LIST roomId 누락 시 ERROR(연결 유지)");

        String id5 = uuid();
        a.send("SCHEDULE_CREATE", id5, room); // date·title·time·memo 누락
        Message e5 = a.expect("ERROR");
        check(e5.field(0).equals("INVALID_SCHEDULE") && e5.field(2).equals(id5), "SCHEDULE_CREATE 필드 누락 시 ERROR(연결 유지)");

        String id6 = uuid();
        a.send("SCHEDULE_EDIT", id6, "d1"); // expectedRevision·date·title·time·memo 누락
        Message e6 = a.expect("ERROR");
        check(e6.field(2).equals(id6), "SCHEDULE_EDIT 필드 누락 시 ERROR(연결 유지)");

        String id7 = uuid();
        a.send("SCHEDULE_DELETE", id7); // scheduleId·expectedRevision 누락
        Message e7 = a.expect("ERROR");
        check(e7.field(0).equals("INVALID_SCHEDULE") && e7.field(2).equals(id7), "SCHEDULE_DELETE 필드 누락 시 ERROR(연결 유지)");

        a.send("SCHEDULE_LIST"); // roomId·date 누락
        a.expectError("NOT_IN_ROOM", "SCHEDULE_LIST roomId 누락 시 ERROR(연결 유지)");

        // requestId 자체도 누락(필드 0개)되는 극단적인 경우
        a.send("TODO_CREATE");
        Message e8 = a.expect("ERROR");
        check(e8.field(0).equals("INVALID_TODO") && e8.field(2).isEmpty(), "TODO_CREATE 전체 필드 누락(requestId 포함) 시 ERROR");

        // 연결이 여전히 살아있고 정상 요청도 처리됨을 확인(회귀 검사)
        a.send("ROOM_LIST");
        check(!a.expect("ROOMS").fields().isEmpty(), "필드 누락 요청들 이후에도 연결·정상 요청 처리 유지");
        String okId = uuid();
        a.send("TODO_CREATE", okId, room, "정상 생성", "누락-가", "본문", "", "", "");
        check(a.expect("TODO_CREATED").field(1).equals(okId), "필드 누락 이후에도 정상적인 할 일 생성 가능");

        a.close();
    }

    /** 지원님 리뷰(머지 전 P2 2건)에서 지적된 두 문제를 실제로 재현해 수정을 확인한다. */
    private static void todoScheduleReviewFixChecks(int port) throws Exception {
        Client a = new Client(port); a.hello("리뷰-가");
        a.send("ROOM_CREATE", "리뷰방");
        String room = a.expect("ROOM_JOINED").field(0);
        a.expect("ROOM_USERS"); a.expect("SYSTEM"); a.expect("ROOMS");

        // [1] 중복 요청 캐시는 메시지 종류까지 비교해야 한다.
        String todoRequestId = uuid();
        a.send("TODO_CREATE", todoRequestId, room, "삭제될 할 일", "리뷰-가", "본문", "", "", "");
        String todoId = a.expect("TODO_CREATED").field(2);
        String scheduleRequestId = uuid();
        a.send("SCHEDULE_CREATE", scheduleRequestId, room, "2026-12-01", "삭제될 일정", "", "");
        String scheduleId = a.expect("SCHEDULE_CREATED").field(2);

        String sharedId = uuid();
        a.send("TODO_DELETE", sharedId, todoId, "1");
        Message todoDeleted = a.expect("TODO_DELETED");
        check(todoDeleted.fields().equals(List.of(room, sharedId, todoId)), "TODO_DELETE 정상 처리");

        // 같은 requestId, 같은 필드 값이지만 '종류'가 다른 요청 → 캐시를 그대로 재전송하면 안 된다.
        a.send("SCHEDULE_DELETE", sharedId, todoId, "1");
        Message mismatch = a.expect("ERROR");
        check(mismatch.field(0).equals("INVALID_SCHEDULE") && mismatch.field(2).equals(sharedId),
                "같은 requestId·필드라도 메시지 종류가 다르면 거부(TODO_DELETED가 재전송되면 안 됨)");

        // 원래 TODO_DELETE 기록은 그대로 남아있어야 한다: 같은 종류·같은 내용으로 다시 보내면 정상 재생.
        a.send("TODO_DELETE", sharedId, todoId, "1");
        Message replay = a.expect("TODO_DELETED");
        check(replay.fields().equals(todoDeleted.fields()), "원래 TODO_DELETE 기록은 보존되어 재전송됨");

        // 방금 만든 일정은 그대로 남아있어야 한다(SCHEDULE_DELETE가 잘못 처리되지 않았으므로).
        a.send("SCHEDULE_LIST", room, "");
        check(a.expect("SCHEDULE_LIST_START").field(1).equals("1"), "일정은 삭제되지 않고 그대로 남음");
        a.expect("SCHEDULE_ITEM"); a.expect("SCHEDULE_LIST_END");

        // [2] 선택 입력 필드를 통째로 생략하면 기존 값을 지우지 말고 오류로 거부해야 한다.
        String fullId = uuid();
        a.send("TODO_CREATE", fullId, room, "담당자·마감일 있는 할 일", "리뷰-가", "본문", "", "2026-12-01", "12:00");
        Message full = a.expect("TODO_CREATED");
        String fullTodoId = full.field(2);
        check(full.field(7).equals("2026-12-01") && full.field(8).equals("12:00"), "초기 마감일·시간 확인");

        a.send("TODO_EDIT", uuid(), fullTodoId, "1", "제목만 보낸 수정"); // assignee·dueDate·dueTime 필드 자체 생략
        Message partial = a.expect("ERROR");
        check(partial.field(0).equals("INVALID_TODO"), "뒤쪽 필드가 생략된 TODO_EDIT는 거부됨");

        a.send("TODO_LIST", room);
        int count = Integer.parseInt(a.expect("TODO_LIST_START").field(1));
        Message stillFull = null;
        for (int i = 0; i < count; i++) {
            Message item = a.expect("TODO_ITEM");
            if (item.field(0).equals(fullTodoId)) stillFull = item;
        }
        a.expect("TODO_LIST_END");
        check(stillFull != null && stillFull.field(1).equals("1") && stillFull.field(5).equals("2026-12-01") && stillFull.field(6).equals("12:00"),
                "필드 생략 요청이 거부된 뒤에도 기존 마감일·시간이 지워지지 않음(revision도 그대로)");

        // SCHEDULE_EDIT도 같은 구조(time/memo 생략)로 확인한다.
        String fullScheduleRequestId = uuid();
        a.send("SCHEDULE_CREATE", fullScheduleRequestId, room, "2026-12-25", "시간·메모 있는 일정", "19:00", "선물 사기");
        Message fullSchedule = a.expect("SCHEDULE_CREATED");
        String fullScheduleId = fullSchedule.field(2);

        a.send("SCHEDULE_EDIT", uuid(), fullScheduleId, "1", "2026-12-25", "제목만 수정"); // time·memo 필드 생략
        Message partialSchedule = a.expect("ERROR");
        check(partialSchedule.field(0).equals("INVALID_SCHEDULE"), "뒤쪽 필드가 생략된 SCHEDULE_EDIT도 거부됨");

        a.send("SCHEDULE_LIST", room, "2026-12-25");
        a.expect("SCHEDULE_LIST_START");
        Message scheduleItem = a.expect("SCHEDULE_ITEM");
        a.expect("SCHEDULE_LIST_END");
        check(scheduleItem.field(1).equals("1") && scheduleItem.field(4).equals("19:00") && scheduleItem.field(5).equals("선물 사기"),
                "필드 생략 요청이 거부된 뒤에도 기존 시간·메모가 지워지지 않음(revision도 그대로)");

        a.close();
    }
}
