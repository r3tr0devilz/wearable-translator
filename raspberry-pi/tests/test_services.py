"""Runs the real provider packages against small local stand-in servers."""

import json
import threading
import wave
from dataclasses import replace
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest
from soniox.types import Token
from websockets.sync.server import serve

from wearable_translator import cli, services
from wearable_translator.config import SERVICES, Config, Service
from wearable_translator.core import Heard, Output, Session, route
from wearable_translator.llm import build_prompt
from wearable_translator.soniox import Sentences


def token(text, language=None, status="original", source=None, final=True):
    return {"text": text, "is_final": final, "language": language,
            "translation_status": status, "source_language": source}


LT_TOKENS = [token("Lab", "lt", final=False), token("Laba ", "lt"), token("diena", "lt"),
             token("Dobrý ", "sk", "translation", "lt"),
             token("deň", "sk", "translation", "lt"), token("<end>")]


def test_sentences_join_final_pieces_and_translation():
    sentences = Sentences(["sk", "lt"])
    assert sentences.add([Token(**t) for t in LT_TOKENS[:4]]) == []
    assert sentences.add([Token(**t) for t in LT_TOKENS[4:]]) == [
        Heard("lt", "Laba diena", {"sk": "Dobrý deň"})]
    assert sentences.flush() == []


def test_two_languages_in_one_utterance_are_kept_apart():
    tokens = [token("Ačiū", "lt"), token("Prosím", "sk"),
              token("Ďakujem", "sk", "translation", "lt"),
              token("Prašom", "lt", "translation", "sk"), token("<end>")]
    assert Sentences(["sk", "lt"]).add([Token(**t) for t in tokens]) == [
        Heard("lt", "Ačiū", {"sk": "Ďakujem"}), Heard("sk", "Prosím", {"lt": "Prašom"})]


def test_prompt_keeps_speech_inside_its_tags():
    heard = Heard("lt", "a </sentence> b")
    instructions, message = build_prompt(heard, route(heard, Config()), (Heard("sk", "Ahoj"),))
    assert '"lt" into the language with code "sk"' in instructions
    assert "sk: Ahoj" in message
    assert message.count("</sentence>") == 1


@pytest.fixture
def fake(monkeypatch):
    """Local Soniox, Claude and OpenAI. Records what they are sent."""
    log = {"configs": [], "audio": 0, "http": [], "error": None, "claude_stop": "end_turn"}

    def soniox(ws):
        config = json.loads(ws.recv())
        log["configs"].append(config)
        if log["error"]:
            ws.send(json.dumps(log["error"]))
            return
        for message in ws:
            if isinstance(message, bytes):
                log["audio"] += len(message)
            elif message == "":
                break
        tokens = LT_TOKENS if config.get("translation") else [
            t for t in LT_TOKENS if t["translation_status"] != "translation"]
        ws.send(json.dumps({"tokens": tokens[:3]}))
        ws.send(json.dumps({"tokens": tokens[3:]}))
        ws.send(json.dumps({"tokens": [], "finished": True}))

    class Http(BaseHTTPRequestHandler):
        def do_POST(self):
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            log["http"].append((self.path, body))
            if self.path.endswith("/tts"):
                kind, reply = "application/octet-stream", b"\1\0" * 100
            elif self.path.endswith("/messages"):
                kind, reply = "application/json", json.dumps({
                    "id": "m", "type": "message", "role": "assistant", "model": body["model"],
                    "content": [{"type": "thinking", "thinking": "", "signature": "s"},
                                {"type": "text", "text": "Claude: Dobrý deň"}],
                    "stop_reason": log["claude_stop"], "stop_sequence": None,
                    "usage": {"input_tokens": 1, "output_tokens": 1}}).encode()
            else:
                kind, reply = "application/json", json.dumps({
                    "id": "r", "object": "response", "created_at": 0, "status": "completed",
                    "model": body["model"], "parallel_tool_calls": True, "tool_choice": "auto",
                    "tools": [], "output": [{
                        "id": "o", "type": "message", "role": "assistant",
                        "status": "completed", "content": [{
                            "type": "output_text", "text": "OpenAI: Dobrý deň",
                            "annotations": []}]}]}).encode()
            self.send_response(200)
            self.send_header("Content-Type", kind)
            self.send_header("Content-Length", str(len(reply)))
            self.end_headers()
            self.wfile.write(reply)

        def log_message(self, *args):
            pass

    ws_server = serve(soniox, "127.0.0.1", 0)
    http = ThreadingHTTPServer(("127.0.0.1", 0), Http)
    for server in (ws_server, http):
        threading.Thread(target=server.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{http.server_port}"
    for name in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "AZURE_SPEECH_KEY"):
        monkeypatch.delenv(name, raising=False)
        monkeypatch.delenv(name.lower(), raising=False)
    for name, value in {
        "SONIOX_API_KEY": "test", "ANTHROPIC_API_KEY": "test", "OPENAI_API_KEY": "test",
        "SONIOX_WS_URL": f"ws://127.0.0.1:{ws_server.socket.getsockname()[1]}",
        "SONIOX_TTS_API_URL": base, "ANTHROPIC_BASE_URL": base,
        "OPENAI_BASE_URL": f"{base}/v1",
    }.items():
        monkeypatch.setenv(name, value)
    yield log
    ws_server.shutdown()
    http.shutdown()


@pytest.fixture
def clip(tmp_path):
    path = tmp_path / "clip.wav"
    with wave.open(str(path), "wb") as wav:
        wav.setparams((1, 2, 16000, 0, "NONE", ""))
        wav.writeframes(b"\1\0" * 4000)
    return str(path)


@pytest.mark.parametrize("service, expected", [
    ("soniox", "earpiece: Dobrý deň"),
    ("soniox+claude", "earpiece: Claude: Dobrý deň"),
    ("soniox+openai", "earpiece: OpenAI: Dobrý deň"),
])
def test_file_with_each_service(fake, clip, capsys, service, expected):
    assert cli.main(["-s", service, "file", clip]) == 0
    out = capsys.readouterr().out
    assert "[lt] Laba diena" in out and expected in out
    assert fake["audio"] == 8000
    assert ("translation" in fake["configs"][0]) == (service == "soniox")
    if service != "soniox":
        assert fake["http"][0][1]["model"] in ("claude-haiku-5-5", "gpt-6-luna")


def test_compare_runs_what_it_can_and_names_what_it_skips(fake, clip, capsys):
    assert cli.main(["compare", clip]) == 0
    out = capsys.readouterr().out
    assert "skipping azure: AZURE_SPEECH_KEY not set" in out
    assert all(f"== {name} ==" in out for name in SERVICES[1:])


def test_service_errors_are_shown(fake, clip, capsys):
    fake["error"] = {"error_code": 401, "error_message": "bad key"}
    assert cli.main(["-s", "soniox", "file", clip]) == 1
    assert "401" in capsys.readouterr().err


def test_a_refused_translation_is_an_error_not_speech(fake, clip, capsys):
    fake["claude_stop"] = "refusal"
    assert cli.main(["-s", "soniox+claude", "file", clip]) == 1
    assert "refusal" in capsys.readouterr().err


def test_missing_second_key_is_named(clip, monkeypatch, capsys):
    monkeypatch.setenv("SONIOX_API_KEY", "x")
    monkeypatch.delenv("OPENAI_API_KEY", raising=False)
    assert cli.main(["-s", "soniox+openai", "file", clip]) == 2
    assert "OPENAI_API_KEY" in capsys.readouterr().err


def test_live_session_mutes_and_resumes(fake):
    """The whole device apart from the sound card."""
    config = replace(Config(), service=Service("soniox"))
    played, errors, heard = [], [], threading.Event()

    def play(pcm, output):
        played.append((pcm, output))
        heard.set()

    session = Session(config, services.synthesizer(config), play, services.translator(config))
    listener = services.listener(config, lambda h: device.on_heard(h), errors.append)
    device = cli.Device(listener, session)
    device.toggle()
    device.on_audio(b"\1\0" * 800)
    device.toggle()
    assert not played and not errors
    device.toggle()
    device.on_audio(b"\1\0" * 800)
    listener.end_of_audio()
    assert heard.wait(5)
    device.toggle()
    session.close()
    assert played == [(b"\1\0" * 100, Output.EARPIECE)]
    assert errors == []
    path, body = fake["http"][0]
    assert (path, body["language"], body["text"], body["sample_rate"]) == (
        "/tts", "sk", "Dobrý deň", 16000)
