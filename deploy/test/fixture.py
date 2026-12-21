"""Telegram и llama.cpp для изолированного стенда. Управление через файлы в /control."""

import json
import re
import ssl
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

CONTROL = Path("/control")
USER = {"id": 12345}
CHAT = {"id": 12345, "type": "private"}
MANUAL = "Проверить стенд TASK_CANARY"
ACTION = "Я проверю смету"
TRANSCRIPT = f"Анна: {ACTION}."


def check(condition, message):
    if not condition:
        raise ValueError(message)


def completion(body):
    source = json.loads(body["messages"][-1]["content"])
    check(source["transcript"].strip() == TRANSCRIPT, "Модель получила другой транскрипт")
    check("Анна" in source["owner_names"], "Не настроено имя владельца")
    summary = {
        "topics": ["Проверка сметы"],
        "agreements": [{"text": "Анна проверит смету.", "evidence": TRANSCRIPT}],
        "ambiguous_names": [],
        "owner_actions": [{
            "task": ACTION, "assignee": "Анна", "kind": "promise", "evidence": TRANSCRIPT,
            "speaker_binding": "", "assignee_phrase": "",
        }],
    }
    return {"choices": [{"index": 0, "finish_reason": "stop",
                         "message": {"role": "assistant", "content": json.dumps(summary)}}]}


class Telegram:
    def __init__(self):
        self.pending = []
        self.sequence = 0
        self.stage = "start"
        self.manual_id = None
        self.callback_answered = False

    def enqueue(self, **payload):
        self.sequence += 1
        self.pending.append({"update_id": self.sequence, **payload})

    def command(self, text):
        self.enqueue(message={"from": USER, "chat": CHAT, "text": text})

    def updates(self, offset):
        # После падения до подтверждения Telegram повторяет тот же update_id.
        self.pending = [u for u in self.pending if u["update_id"] >= offset]
        if self.stage == "start" and (CONTROL / "add").exists():
            self.command("/add_task " + MANUAL)
            self.stage = "adding"
        # Ждём и ответ, и offset. Иначе после потери SQLite повтор /add_task
        # мог бы создать такую же задачу в пустой базе и скрыть потерю.
        if self.stage == "ack" and not self.pending:
            self.stage = "added"
            (CONTROL / "added").touch()
        if self.stage == "added" and (CONTROL / "summary").exists():
            self.command("/summary")
            self.stage = "before"
            self.deadline = time.monotonic() + 10
        return self.pending[:1]

    def message(self, body):
        check(body["chat_id"] == CHAT["id"], "Неверный получатель")
        text = body["text"]
        rows = body.get("reply_markup", {}).get("inline_keyboard", [])
        buttons = [button["callback_data"] for row in rows for button in row]
        if text == f"Добавил задачу „{MANUAL}“.":
            check(self.stage in ("adding", "ack") and len(buttons) == 1, "Ошибка /add_task")
            button = re.fullmatch(r"complete_task:([1-9]\d*)", buttons[0])
            check(button and self.manual_id in (None, button[1]), "Изменился ID задачи")
            self.manual_id = button[1]
            self.stage = "ack"
        elif text.startswith("Бриф на "):
            # Запланированный бриф возможен и вне запроса /summary.
            if self.stage in ("before", "after"):
                self.brief(text, buttons)
        else:
            check(self.stage == "closing" and self.callback_answered and text == "Задача выполнена.",
                  "Неожиданный ответ бота или нет подтверждения кнопки")
            self.command("/summary")
            self.stage = "after"

    def brief(self, text, buttons):
        tasks = re.findall(r"^№(\d+) (.+)$", text, re.MULTILINE)
        check((self.manual_id, MANUAL) in tasks, "После пересоздания нет задачи с исходным ID")
        check(buttons == ["complete_task:" + task_id for task_id, _ in tasks], "Неверные кнопки задач")
        if self.stage == "after":
            check(len(tasks) == 1 and ACTION not in text, "В брифе осталась закрытая задача")
            self.stage = "passed"
            (CONTROL / "passed").touch()
            return
        # Сначала публикуется заметка, затем фиксируются задачи встречи.
        if len(tasks) == 1 and time.monotonic() < self.deadline:
            self.command("/summary")
            return
        check(len(tasks) == 2 and tasks[1][1] == ACTION and tasks[1][0] != self.manual_id,
              "Ожидались исходная задача и одно обещание из встречи")
        self.enqueue(callback_query={"id": "close", "from": USER, "message": {"chat": CHAT},
                                    "data": buttons[1]})
        self.stage = "closing"

    def call(self, method, body):
        if method == "getMe":
            return {"username": "fixture_bot"}
        if method == "getUpdates":
            return self.updates(body.get("offset", 0))
        if method == "answerCallbackQuery":
            check(body == {"callback_query_id": "close"}, "Неверный ответ на кнопку")
            self.callback_answered = True
            return True
        check(method == "sendMessage", "Неизвестный метод Telegram")
        self.message(body)
        return {"message_id": self.sequence}


class Handler(BaseHTTPRequestHandler):
    telegram = Telegram()
    lock = threading.Lock()
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass  # В пути Telegram находится токен.

    def read_body(self):
        if self.headers.get("Transfer-Encoding", "").lower() != "chunked":
            return self.rfile.read(int(self.headers["Content-Length"]))
        # Spring AI отправляет JSON без заранее известной длины.
        data = bytearray()
        while size := int(self.rfile.readline(), 16):
            data.extend(self.rfile.read(size))
            self.rfile.readline()
        self.rfile.readline()
        return data

    def do_POST(self):
        try:
            body = json.loads(self.read_body())
            if self.path.endswith("/chat/completions"):
                result = completion(body)
            else:
                method = self.path.rsplit("/", 1)[-1]
                if method == "getUpdates":
                    time.sleep(0.25)
                with self.lock:
                    result = {"ok": True, "result": self.telegram.call(method, body)}
        except (ValueError, KeyError, TypeError, IndexError) as error:
            (CONTROL / "failed").write_text(f"{self.telegram.stage}: {error}\n", encoding="utf-8")
            self.send_error(400)
            return
        data = json.dumps(result).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


if __name__ == "__main__":
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain("/tls/cert.pem", "/tls/key.pem")
    with ThreadingHTTPServer(("0.0.0.0", 443), Handler) as server:
        server.socket = tls.wrap_socket(server.socket, server_side=True)
        (CONTROL / "ready").touch()
        server.serve_forever()
