import socket
import struct
import cv2
import numpy as np
import mediapipe as mp
import time

HOST = '0.0.0.0'
PORT = 1234

mp_hands = mp.solutions.hands
mp_draw = mp.solutions.drawing_utils

hands = mp_hands.Hands(
    static_image_mode=False,
    max_num_hands=1,
    min_detection_confidence=0.6,
    min_tracking_confidence=0.6
)

def is_ya_gesture(hand_landmarks):
    lm = hand_landmarks.landmark
    INDEX_TIP, INDEX_PIP = 8, 6
    MIDDLE_TIP, MIDDLE_PIP = 12, 10
    RING_TIP, RING_PIP = 16, 14
    PINKY_TIP, PINKY_PIP = 20, 18

    return (
        lm[INDEX_TIP].y < lm[INDEX_PIP].y and
        lm[MIDDLE_TIP].y < lm[MIDDLE_PIP].y and
        lm[RING_TIP].y > lm[RING_PIP].y and
        lm[PINKY_TIP].y > lm[PINKY_PIP].y
    )

def is_gun_gesture(hand_landmarks):
    lm = hand_landmarks.landmark
    THUMB_TIP, THUMB_IP = 4, 3
    INDEX_TIP, INDEX_PIP = 8, 6
    MIDDLE_TIP, MIDDLE_PIP = 12, 10
    RING_TIP, RING_PIP = 16, 14
    PINKY_TIP, PINKY_PIP = 20, 18

    thumb_up = lm[THUMB_TIP].x > lm[THUMB_IP].x
    index_up = lm[INDEX_TIP].y < lm[INDEX_PIP].y

    middle_down = lm[MIDDLE_TIP].y > lm[MIDDLE_PIP].y
    ring_down = lm[RING_TIP].y > lm[RING_PIP].y
    pinky_down = lm[PINKY_TIP].y > lm[PINKY_PIP].y

    index_dx = abs(lm[INDEX_TIP].x - lm[INDEX_PIP].x)
    index_dy = abs(lm[INDEX_TIP].y - lm[INDEX_PIP].y)
    index_horizontal = index_dx > index_dy * 1.2

    return (
        thumb_up and index_up and index_horizontal and
        middle_down and ring_down and pinky_down
    )

# =========================
# Socket Server
# =========================
server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
server.bind((HOST, PORT))
server.listen(1)

server.settimeout(1.0)  # ★【新增】避免 accept 永久阻塞

print(f"[Server] Listening on {PORT} ...")

# ★【修改】accept with timeout
while True:
    try:
        conn, addr = server.accept()
        break
    except socket.timeout:
        continue

print(f"[Server] Zenbo connected from {addr}")

conn.settimeout(1.0)  # ★【新增】避免 recv 永久阻塞

try:
    gesture_last_sent = {"YA": 0, "GUN": 0}
    GESTURE_COOLDOWN = {"YA": 4.0, "GUN": 4.0}

    while True:
        try:
            data_len_bytes = conn.recv(4)
        except socket.timeout:
            continue

        if not data_len_bytes:
            break

        data_len = struct.unpack(">I", data_len_bytes)[0]

        data = b""
        while len(data) < data_len:
            packet = conn.recv(data_len - len(data))
            if not packet:
                break
            data += packet

        jpg = np.frombuffer(data, dtype=np.uint8)
        frame = cv2.imdecode(jpg, cv2.IMREAD_COLOR)
        if frame is None:
            continue

        rgb = cv2.cvtColor(frame, cv2.COLOR_BGR2RGB)
        result = hands.process(rgb)

        gesture = "NONE"
        if result.multi_hand_landmarks:
            for hand_landmarks in result.multi_hand_landmarks:
                if is_gun_gesture(hand_landmarks):
                    gesture = "GUN"
                elif is_ya_gesture(hand_landmarks):
                    gesture = "YA"

                mp_draw.draw_landmarks(
                    frame, hand_landmarks, mp_hands.HAND_CONNECTIONS
                )

        cv2.putText(frame, f"Gesture: {gesture}", (20, 40),
                    cv2.FONT_HERSHEY_SIMPLEX, 1, (0, 255, 0), 2)

        cv2.imshow("Zenbo Detect Server", frame)

        now = time.time()
        if gesture in gesture_last_sent:
            if now - gesture_last_sent[gesture] > GESTURE_COOLDOWN[gesture]:
                conn.sendall((gesture + "\n").encode())
                gesture_last_sent[gesture] = now
                print(f"SEND: {gesture}")

        if cv2.waitKey(1) & 0xFF == 27:
            break

except KeyboardInterrupt:
    print("[Server] Ctrl+C detected, shutting down...")

finally:
    conn.close()
    server.close()
    cv2.destroyAllWindows()
    print("[Server] Closed")
