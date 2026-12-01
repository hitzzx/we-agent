#!/usr/bin/env python3
"""
wechat-echo（微回声）· 个人微信小号消息中继服务

入站：好友消息 -> agent APP 直接 POST /callback -> 本服务 -> 自动回复一条 + 通知苹果大号
出站：大号给小号发 "@昵称 内容" -> 回调 -> 本服务解析 -> 写入本地待发队列
      -> agent APP 轮询 GET /commands 取走并由小号代发 -> ack

设计要点：
- 不依赖 WorkTool APP 或任何第三方服务端，链路两端都在自己的仓库里。
- /callback 只做校验 + 入队，业务处理放进后台线程池，立即返回。
- 所有接口用 CALLBACK_TOKEN 鉴权（header X-Callback-Token 或 query token）。
- 待发指令持久化到 outbox.json 并带租约：APP 只有发送成功才 ack，
  ack 前不会并发下发，租约超时会自动重发，重启不丢指令。
- 去重 + 「每人只自动回复一次」状态持久化，防止重启后重复回复。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import logging
import os
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import uuid
from collections import deque
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime
from pathlib import Path
from typing import Any

from dotenv import load_dotenv
from flask import Flask, jsonify, request

BASE_DIR = Path(__file__).resolve().parent
load_dotenv(BASE_DIR / ".env")


# ---------------------------------------------------------------- 配置
def _env(name: str, default: str = "") -> str:
    return os.getenv(name, default).strip()


def _bool(name: str, default: bool = False) -> bool:
    raw = _env(name, "true" if default else "false").lower()
    return raw in ("1", "true", "yes", "on")


def _int(name: str, default: int) -> int:
    try:
        return int(_env(name, str(default)))
    except ValueError:
        return default


class Config:
    CALLBACK_TOKEN = _env("CALLBACK_TOKEN")

    # 苹果大号在【小号通讯录里显示的名字 / 备注名】，必须与回调 receivedName 一致
    BIG_ACCOUNT_NAME = _env("BIG_ACCOUNT_NAME")

    AUTO_REPLY_ENABLED = _bool("AUTO_REPLY_ENABLED", True)
    AUTO_REPLY_TEXT = _env("AUTO_REPLY_TEXT", "你好，消息已收到，我稍后回复你。")
    AUTO_REPLY_ONCE = _bool("AUTO_REPLY_ONCE", True)

    # wechat | bark | both | none
    NOTIFY_MODE = _env("NOTIFY_MODE", "wechat").lower()
    BARK_URL = _env("BARK_URL")
    BARK_DEVICE_KEY = _env("BARK_DEVICE_KEY")

    # 微信代发会把微信拉到前台，而微信在前台时不再弹新消息通知、还会清掉通知栏，
    # 端侧三条采集通道（通知监听 / 通知事件 / 节点树）会同时失效，连续消息会漏采。
    # 因此入站后先等消息静默，再把同一人的多条消息合并成一条指令下发（只做一次 UI 操作）。
    # 0 = 关闭（恢复逐条实时下发，仅建议在 NOTIFY_MODE=bark 时使用）
    NOTIFY_DEBOUNCE_SECONDS = _int("NOTIFY_DEBOUNCE_SECONDS", 8)
    NOTIFY_MERGE = _bool("NOTIFY_MERGE", True)

    COMMAND_ACK = _bool("COMMAND_ACK", True)
    COMMAND_LEASE_SECONDS = _int("COMMAND_LEASE_SECONDS", 120)
    DEDUP_WINDOW = _int("DEDUP_WINDOW_SECONDS", 180)
    MAX_WORKERS = _int("MAX_WORKERS", 4)

    STATE_FILE = BASE_DIR / _env("STATE_FILE", "state.json")
    OUTBOX_FILE = BASE_DIR / _env("OUTBOX_FILE", "outbox.json")
    LOG_FILE = BASE_DIR / "logs" / "relay.log"

    HOST = _env("HOST", "0.0.0.0")
    PORT = _int("PORT", 8000)

    @classmethod
    def validate(cls) -> list[str]:
        problems = []
        if not cls.CALLBACK_TOKEN:
            problems.append("CALLBACK_TOKEN 未设置，接口将无鉴权暴露在公网")
        if not cls.BIG_ACCOUNT_NAME:
            problems.append("BIG_ACCOUNT_NAME 未设置（大号在小号里的备注名）")
        if cls.NOTIFY_MODE in ("bark", "both") and not cls.BARK_URL:
            problems.append("NOTIFY_MODE 含 bark 但 BARK_URL 未设置")
        if cls.NOTIFY_MODE not in ("wechat", "bark", "both", "none"):
            problems.append(f"NOTIFY_MODE 取值无效: {cls.NOTIFY_MODE}")
        return problems


# ---------------------------------------------------------------- 日志
def setup_logging() -> logging.Logger:
    logger = logging.getLogger("relay")
    logger.setLevel(logging.INFO)
    logger.handlers.clear()
    logger.propagate = False
    fmt = logging.Formatter("%(asctime)s [%(levelname)s] %(message)s", "%Y-%m-%d %H:%M:%S")

    sh = logging.StreamHandler(sys.stdout)
    sh.setFormatter(fmt)
    logger.addHandler(sh)

    try:
        Config.LOG_FILE.parent.mkdir(parents=True, exist_ok=True)
        fh = logging.FileHandler(Config.LOG_FILE, encoding="utf-8")
        fh.setFormatter(fmt)
        logger.addHandler(fh)
    except OSError as exc:
        logger.warning("无法写入日志文件: %s", exc)

    return logger


log = setup_logging()


# ---------------------------------------------------------------- 状态存储
class StateStore:
    """持久化「已自动回复过的人」和去重窗口，避免重启后重复回复。"""

    def __init__(self, path: Path):
        self.path = path
        self.lock = threading.RLock()
        self.data: dict[str, Any] = {"replied": {}, "seen": {}}
        self._load()

    def _load(self) -> None:
        if not self.path.exists():
            return
        try:
            with self.path.open("r", encoding="utf-8") as fh:
                loaded = json.load(fh)
            if isinstance(loaded, dict):
                self.data.setdefault("replied", {}).update(loaded.get("replied", {}))
                self.data.setdefault("seen", {}).update(loaded.get("seen", {}))
        except (OSError, json.JSONDecodeError) as exc:
            log.warning("读取状态文件失败，将以空状态启动: %s", exc)

    def _save(self) -> None:
        tmp = self.path.with_suffix(self.path.suffix + ".tmp")
        try:
            with tmp.open("w", encoding="utf-8") as fh:
                json.dump(self.data, fh, ensure_ascii=False, indent=2)
            tmp.replace(self.path)
        except OSError as exc:
            log.warning("保存状态文件失败: %s", exc)

    def is_duplicate(self, key: str, now: float) -> bool:
        with self.lock:
            seen = self.data["seen"]
            for k in [k for k, t in seen.items() if now - t > Config.DEDUP_WINDOW]:
                seen.pop(k, None)
            if key in seen:
                return True
            seen[key] = now
            self._save()
            return False

    def already_replied(self, name: str) -> bool:
        with self.lock:
            return name in self.data["replied"]

    def mark_replied(self, name: str) -> None:
        with self.lock:
            self.data["replied"][name] = datetime.now().isoformat(timespec="seconds")
            self._save()


state = StateStore(Config.STATE_FILE)


# ---------------------------------------------------------------- 待发指令队列
class OutboxError(RuntimeError):
    pass


class Outbox:
    """本地待发指令队列：agent APP 轮询取走，发送成功后 ack 移除。

    保持 send_text(title, content, retry) 的签名不变，因此自动回复、通知大号、
    @昵称 代发这些业务逻辑一行都不用改，只是把「调官方 API」换成「入队」。
    """

    def __init__(self, path: Path):
        self.path = path
        self.lock = threading.RLock()
        self.seq = 0
        self.items: list[dict[str, Any]] = []
        self._load()

    def _load(self) -> None:
        if not self.path.exists():
            return
        try:
            with self.path.open("r", encoding="utf-8") as fh:
                data = json.load(fh)
            if isinstance(data, dict):
                self.seq = int(data.get("seq", 0))
                self.items = [
                    item for item in data.get("items", [])
                    if isinstance(item, dict) and item.get("id")
                ]
        except (OSError, ValueError, TypeError) as exc:
            log.warning("读取待发队列失败，将以空队列启动: %s", exc)

    def _save(self) -> None:
        tmp = self.path.with_suffix(self.path.suffix + ".tmp")
        try:
            with tmp.open("w", encoding="utf-8") as fh:
                json.dump({"seq": self.seq, "items": self.items}, fh, ensure_ascii=False, indent=2)
            tmp.replace(self.path)
        except OSError as exc:
            log.warning("保存待发队列失败: %s", exc)

    def send_text(self, title: str, content: str, retry: int = 1,
                  *, delay_seconds: float = 0.0) -> dict:
        """入队一条代发指令。delay_seconds > 0 时到点才允许 APP 取走。"""
        return self._add(title, content, delay_seconds=delay_seconds)

    def merge_or_add(
        self,
        merge_key: str,
        title: str,
        line: str,
        render,
        delay_seconds: float,
    ) -> dict:
        """把静默窗口内同一来源的多条消息合并成一条指令。

        合并对象必须是「还没到下发时间、也从没被 APP 取走过」的队列项；
        一旦 APP 取走过（leasedAt 有值），后续消息另起一条，避免覆盖已发送内容。
        """
        now = time.time()
        if delay_seconds > 0 and Config.NOTIFY_MERGE:
            with self.lock:
                for item in self.items:
                    nb = item.get("notBefore")
                    if (
                        item.get("mergeKey") == merge_key
                        and item.get("leasedAt") is None
                        and isinstance(nb, (int, float))
                        and nb > now
                    ):
                        lines: list[str] = item.get("mergeLines") or []
                        lines.append(line)
                        item["mergeLines"] = lines
                        item["content"] = render(lines)
                        item["notBefore"] = now + delay_seconds
                        self._save()
                        log.info("已合并 %d 条消息 -> %s | %s", len(lines), title, item["id"])
                        return {"code": 0, "id": item["id"], "merged": len(lines)}
        return self._add(
            title, render([line]), delay_seconds=delay_seconds,
            merge_key=merge_key, merge_lines=[line],
        )

    def _add(
        self,
        title: str,
        content: str,
        *,
        delay_seconds: float = 0.0,
        merge_key: str | None = None,
        merge_lines: list[str] | None = None,
    ) -> dict:
        if not title or not content:
            raise OutboxError("title / content 不能为空")
        with self.lock:
            self.seq += 1
            item: dict[str, Any] = {
                "id": f"cmd-{self.seq:08d}",
                "title": title,
                "content": content,
                "createdAt": datetime.now().isoformat(timespec="seconds"),
                "leasedAt": None,
            }
            if delay_seconds > 0:
                item["notBefore"] = time.time() + delay_seconds
            if merge_key:
                item["mergeKey"] = merge_key
                item["mergeLines"] = merge_lines or []
            self.items.append(item)
            self._save()
        suffix = f" | 延迟 {delay_seconds:g}s 下发" if delay_seconds > 0 else ""
        log.info("已入队 -> %s | 内容长度 %d | %s%s", title, len(content), item["id"], suffix)
        return {"code": 0, "id": item["id"], "merged": 1}

    def lease(self, limit: int = 5) -> list[dict]:
        """取出租约已过期的指令；未到下发时间 / 租约内的不会重复下发。"""
        now = time.time()
        with self.lock:
            out = []
            for item in self.items:
                nb = item.get("notBefore")
                if isinstance(nb, (int, float)) and nb > now:
                    continue
                leased = item.get("leasedAt")
                if isinstance(leased, (int, float)) and now - leased < Config.COMMAND_LEASE_SECONDS:
                    continue
                item["leasedAt"] = now
                out.append({
                    "id": item["id"],
                    "title": item["title"],
                    "content": item["content"],
                })
                if len(out) >= limit:
                    break
            if out:
                self._save()
            return out

    def ack(self, ids: list[Any]) -> int:
        if not ids:
            return 0
        wanted = {str(i) for i in ids}
        with self.lock:
            before = len(self.items)
            self.items = [i for i in self.items if i["id"] not in wanted]
            removed = before - len(self.items)
            if removed:
                self._save()
            return removed

    def peek(self, limit: int = 20) -> list[dict]:
        with self.lock:
            return [
                {"id": i["id"], "title": i["title"], "content": i["content"]}
                for i in self.items[:limit]
            ]

    def size(self) -> int:
        with self.lock:
            return len(self.items)

    def clear(self) -> int:
        """面板「清空待发」用：丢弃全部未 ack 指令（不可撤销）。"""
        with self.lock:
            removed = len(self.items)
            self.items = []
            if removed:
                self._save()
            return removed


outbox = Outbox(Config.OUTBOX_FILE)
executor = ThreadPoolExecutor(max_workers=Config.MAX_WORKERS, thread_name_prefix="relay")


# ---------------------------------------------------------------- 面板数据源
# 菜单栏面板只从本机回环读这些接口；数据全部来自本进程内存 + 本地文件 + adb。
def _lan_ip() -> str:
    """取本机局域网 IP（UDP connect 不实际发包，断网也能拿到网卡地址）。"""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.connect(("8.8.8.8", 80))
        return str(sock.getsockname()[0])
    except OSError:
        return "127.0.0.1"
    finally:
        sock.close()


LAN_IP = _lan_ip()


def _adb_bin() -> str | None:
    candidates = [
        shutil.which("adb"),
        "/opt/homebrew/bin/adb",
        "/usr/local/bin/adb",
        str(Path.home() / "Library/Android/sdk/platform-tools/adb"),
    ]
    for path in candidates:
        if path and os.path.isfile(path) and os.access(path, os.X_OK):
            return path
    return None


def _ago(ts: float | None) -> str:
    if not ts:
        return "从未"
    delta = max(0, int(time.time() - ts))
    if delta < 5:
        return "刚刚"
    if delta < 60:
        return f"{delta} 秒前"
    if delta < 3600:
        return f"{delta // 60} 分钟前"
    return f"{delta // 3600} 小时前"


class PanelStats:
    """agent 心跳：面板靠它判断「小号端是否还活着」。"""

    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.started_at = time.time()
        self.last_poll_at: float | None = None
        self.poll_count = 0
        self.last_ack_at: float | None = None
        self.ack_count = 0
        self.last_callback_at: float | None = None
        self.callback_count = 0

    def _mark(self, field: str, count_field: str) -> None:
        with self.lock:
            setattr(self, field, time.time())
            setattr(self, count_field, getattr(self, count_field) + 1)

    def mark_poll(self) -> None:
        self._mark("last_poll_at", "poll_count")

    def mark_ack(self) -> None:
        self._mark("last_ack_at", "ack_count")

    def mark_callback(self) -> None:
        self._mark("last_callback_at", "callback_count")

    def snapshot(self) -> dict[str, Any]:
        with self.lock:
            return {
                "started_at": self.started_at,
                "last_poll_at": self.last_poll_at,
                "poll_count": self.poll_count,
                "last_ack_at": self.last_ack_at,
                "ack_count": self.ack_count,
                "last_callback_at": self.last_callback_at,
                "callback_count": self.callback_count,
            }


class ActivityLog:
    """最近收到的消息（含处理结果），持久化到 logs/messages.jsonl，重启不丢。"""

    MAX_ITEMS = 80

    def __init__(self, path: Path) -> None:
        self.path = path
        self.lock = threading.RLock()
        self.items: deque[dict[str, Any]] = deque(maxlen=self.MAX_ITEMS)
        self._load()

    def _load(self) -> None:
        if not self.path.exists():
            return
        try:
            lines = self.path.read_text(encoding="utf-8").splitlines()[-self.MAX_ITEMS:]
            for line in lines:
                obj = json.loads(line)
                if isinstance(obj, dict):
                    self.items.append(obj)
        except (OSError, ValueError) as exc:
            log.warning("读取消息记录失败: %s", exc)

    def _save_locked(self) -> None:
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            tmp = self.path.with_suffix(".jsonl.tmp")
            with tmp.open("w", encoding="utf-8") as fh:
                for item in self.items:
                    fh.write(json.dumps(item, ensure_ascii=False) + "\n")
            tmp.replace(self.path)
        except OSError as exc:
            log.warning("保存消息记录失败: %s", exc)

    def add(self, msg: dict) -> str:
        sender = str(msg.get("receivedName") or "").strip() or "(未知)"
        spoken = str(msg.get("spoken") or "").strip()
        if not spoken:
            spoken = TEXT_LABELS.get(msg.get("textType"), "[非文本消息]")
        is_big = NORMALIZE(sender) == NORMALIZE(Config.BIG_ACCOUNT_NAME)
        now = datetime.now()
        item = {
            "id": uuid.uuid4().hex[:12],
            "ts": now.isoformat(timespec="seconds"),
            "time": now.strftime("%H:%M:%S"),
            "direction": "out" if is_big else "in",
            "kind": "大号指令" if is_big else "收到消息",
            "sender": sender,
            "content": spoken,
            "result": "处理中…",
            "ok": None,
        }
        with self.lock:
            self.items.append(item)
            self._save_locked()
        return str(item["id"])

    def finish(self, item_id: str, result: str, ok: bool = True) -> None:
        with self.lock:
            for item in self.items:
                if item.get("id") == item_id:
                    item["result"] = result
                    item["ok"] = ok
                    break
            else:
                return
            self._save_locked()

    def snapshot(self, limit: int = 30) -> list[dict]:
        with self.lock:
            return list(reversed(list(self.items)))[:limit]


class PanelProbe:
    """adb 设备 / 无障碍 / 通知使用权 / 亮屏探测，10 秒缓存避免拖慢面板刷新。"""

    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.cache: dict[str, Any] = {}
        self.cache_at = 0.0

    def snapshot(self, ttl: float = 10.0) -> dict[str, Any]:
        with self.lock:
            if self.cache and time.time() - self.cache_at < ttl:
                return dict(self.cache)
        result = self._probe()
        with self.lock:
            self.cache = result
            self.cache_at = time.time()
            return dict(result)

    @staticmethod
    def _probe() -> dict[str, Any]:
        data: dict[str, Any] = {
            "available": False, "device": "", "a11y": False,
            "notification": False, "awake": False, "detail": "未找到 adb",
        }
        adb = _adb_bin()
        if not adb:
            return data
        data["available"] = True
        data["detail"] = "adb 可用"

        def run(args: list[str]) -> str:
            try:
                return subprocess.run(
                    [adb] + args, capture_output=True, text=True, timeout=5,
                ).stdout.strip()
            except (OSError, subprocess.SubprocessError):
                return ""

        devices = [
            line.split("\t")[0].strip()
            for line in run(["devices"]).splitlines()[1:]
            if "\tdevice" in line
        ]
        data["device"] = devices[0] if devices else ""
        if not devices:
            data["detail"] = "adb 已就绪，但没有已授权设备（检查 USB 调试 / MTP / 授权弹窗）"
            return data

        a11y = run(["shell", "settings", "get", "secure", "enabled_accessibility_services"])
        notify = run(["shell", "settings", "get", "secure", "enabled_notification_listeners"])
        power = run(["shell", "dumpsys", "power"])
        data["a11y"] = "org.myemo.weagent" in a11y or "SwitchAccessService" in a11y
        data["notification"] = "org.myemo.weagent" in notify
        data["awake"] = "mWakefulness=Awake" in power
        bits = [
            f"无障碍{'✓' if data['a11y'] else '✗'}",
            f"通知权{'✓' if data['notification'] else '✗'}",
            f"亮屏{'✓' if data['awake'] else '✗'}",
        ]
        data["detail"] = " · ".join(bits)
        return data


stats = PanelStats()
activity = ActivityLog(BASE_DIR / "logs" / "messages.jsonl")
panel_probe = PanelProbe()


def panel_payload() -> dict[str, Any]:
    """组装菜单栏面板需要的全部数据；Swift 端只负责渲染。"""
    now = time.time()
    s = stats.snapshot()
    probe = panel_probe.snapshot()
    problems = Config.validate()
    pending = outbox.size()
    last_poll = s["last_poll_at"]
    online = bool(last_poll and now - last_poll <= 12)
    last_callback = s["last_callback_at"]
    fresh_inbound = bool(last_callback and now - last_callback <= 300)
    auth_ok = probe["a11y"] and probe["notification"] and probe["awake"]
    token = Config.CALLBACK_TOKEN
    masked = (token[:4] + "…" + token[-3:]) if len(token) > 8 else ""
    token_value = (f"已设置 · {masked}" if len(token) > 8
                   else f"已设置 · {len(token)} 位" if token else "未设置 · 接口无鉴权")
    poll_value = ("在线 · " if online else "离线 · ") + (_ago(last_poll) if last_poll else "从未轮询")

    checks = [
        {"title": "中继服务", "value": f"运行中 · :{Config.PORT} · {int((now - s['started_at']) // 60)} 分钟",
         "ok": True, "hint": f"PID {os.getpid()}，{_ago(s['started_at'])}启动"},
        {"title": "局域网地址", "value": f"http://{LAN_IP}:{Config.PORT}", "ok": LAN_IP != "127.0.0.1",
         "hint": "手机 APP 设置页要填这个地址"},
        {"title": "鉴权 Token", "value": token_value, "ok": bool(token),
         "hint": "APP 设置页必须完全一致"},
        {"title": "配置校验", "value": "全部就绪" if not problems else "；".join(problems),
         "ok": not problems, "hint": "来自 .env 的启动校验"},
        {"title": "小号端 weAgent", "value": poll_value,
         "ok": online, "hint": f"累计轮询 {s['poll_count']} 次；判在线阈值 12 秒"},
        {"title": "安卓设备 adb", "value": probe["device"] or "未连接", "ok": bool(probe["device"]),
         "hint": probe["detail"]},
        {"title": "端侧授权", "value": probe["detail"] if probe["device"] else "设备未连接，无法检查",
         "ok": auth_ok, "hint": "无障碍 + 通知使用权 + 屏幕常亮"},
        {"title": "待发队列", "value": f"{pending} 条 · 自动回复{'开' if Config.AUTO_REPLY_ENABLED else '关'}",
         "ok": pending == 0, "hint": "指令由 APP 取走并 ack 后移除"},
        {"title": "最近入站", "value": _ago(last_callback) if last_callback else "暂无消息",
         "ok": fresh_inbound, "hint": f"累计回调 {s['callback_count']} 次，ack {s['ack_count']} 次"},
    ]

    recent_logs: list[str] = []
    try:
        recent_logs = Config.LOG_FILE.read_text(encoding="utf-8").splitlines()[-15:]
    except OSError:
        pass

    return {
        "ok": True,
        "time": datetime.now().isoformat(timespec="seconds"),
        "service": {
            "pid": os.getpid(), "port": Config.PORT, "host": Config.HOST,
            "lan_ip": LAN_IP, "lan_url": f"http://{LAN_IP}:{Config.PORT}",
            "uptime_s": int(now - s["started_at"]),
        },
        "config": {
            "big_account": Config.BIG_ACCOUNT_NAME,
            "auto_reply_enabled": Config.AUTO_REPLY_ENABLED,
            "auto_reply_once": Config.AUTO_REPLY_ONCE,
            "notify_mode": Config.NOTIFY_MODE,
            "token_set": bool(token),
            "problems": problems,
        },
        "agent": dict(s, online=online, last_poll_ago=_ago(last_poll)),
        "adb": probe,
        "outbox": {"pending": pending, "items": outbox.peek(5)},
        "stats": {"replied_people": len(state.data.get("replied", {}))},
        "checks": checks,
        "messages": activity.snapshot(30),
        "recent_logs": recent_logs,
    }


# ---------------------------------------------------------------- 业务逻辑
NORMALIZE = lambda s: (s or "").strip().casefold()

# @昵称 内容 / @昵称:内容 / @昵称：内容
COMMAND_RE = re.compile(r"^@([^\s:：]+)[\s:：]+([\s\S]+)$")

TEXT_LABELS = {
    0: "未知消息",
    2: "图片",
    3: "语音",
    5: "视频",
    7: "小程序",
    8: "链接",
    9: "文件",
    13: "合并记录",
    15: "引用消息",
}


def is_private_chat(msg: dict) -> bool:
    room_type = msg.get("roomType")
    if room_type in (2, 4):
        return True
    if room_type in (1, 3):
        return False
    return not msg.get("groupName")


def parse_command(text: str) -> tuple[str, str] | None:
    match = COMMAND_RE.match(text.strip())
    if not match:
        return None
    return match.group(1).strip(), match.group(2).strip()


def message_fingerprint(msg: dict) -> str:
    message_id = str(msg.get("messageId") or "").strip()
    raw = message_id or "|".join(
        str(msg.get(k, "")) for k in ("receivedName", "spoken", "roomType", "textType")
    )
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def render_notify(sender: str, lines: list[str]) -> str:
    """静默窗口内同一人的多条消息合并成一条微信，避免多次拉起微信前台。"""
    if len(lines) == 1:
        return f"【小号·{sender}】{lines[0]}"
    joined = " | ".join(lines)
    if len(joined) > 420:
        joined = joined[:420] + "…"
    return f"【小号·{sender}】{len(lines)}条新消息：{joined}"


def notify_big_account(sender: str, display: str) -> None:
    body = render_notify(sender, [display])
    errors = []

    if Config.NOTIFY_MODE in ("wechat", "both"):
        try:
            if Config.NOTIFY_DEBOUNCE_SECONDS > 0:
                outbox.merge_or_add(
                    f"notify:{sender}",
                    Config.BIG_ACCOUNT_NAME,
                    display,
                    lambda lines: render_notify(sender, lines),
                    Config.NOTIFY_DEBOUNCE_SECONDS,
                )
            else:
                outbox.send_text(Config.BIG_ACCOUNT_NAME, body)
        except OutboxError as exc:
            errors.append(f"微信通知失败: {exc}")

    if Config.NOTIFY_MODE in ("bark", "both"):
        try:
            import requests

            if Config.BARK_URL.rstrip("/").endswith("/push"):
                payload = {
                    "device_key": Config.BARK_DEVICE_KEY,
                    "title": f"小号消息 · {sender}",
                    "body": display,
                }
            else:
                payload = {"title": f"小号消息 · {sender}", "body": display}
            resp = requests.post(Config.BARK_URL, json=payload, timeout=15)
            resp.raise_for_status()
            log.info("已通过 Bark 推送通知")
        except Exception as exc:
            errors.append(f"Bark 推送失败: {exc}")

    for err in errors:
        log.warning(err)


def handle_inbound(msg: dict, sender: str, spoken: str) -> tuple[str, bool]:
    text_type = msg.get("textType")
    display = spoken if spoken else TEXT_LABELS.get(text_type, "消息")
    parts: list[str] = []

    if Config.AUTO_REPLY_ENABLED:
        if not Config.AUTO_REPLY_ONCE or not state.already_replied(sender):
            try:
                outbox.send_text(
                    sender, Config.AUTO_REPLY_TEXT,
                    delay_seconds=Config.NOTIFY_DEBOUNCE_SECONDS,
                )
                state.mark_replied(sender)
                log.info("已自动回复 %s（静默窗口后下发）", sender)
                parts.append("已自动回复")
            except OutboxError as exc:
                log.warning("自动回复 %s 失败: %s", sender, exc)
                parts.append("自动回复失败")
                notify_big_account(sender, display)
                return " · ".join(parts + ["已通知大号"]), False
        else:
            log.info("跳过自动回复：%s 已回复过", sender)
            parts.append("已回复过，跳过")
    else:
        parts.append("自动回复关闭")

    notify_big_account(sender, display)
    parts.append("未通知大号" if Config.NOTIFY_MODE == "none" else "已通知大号")
    return " · ".join(parts), True


def handle_outbound(msg: dict, spoken: str) -> tuple[str, bool]:
    parsed = parse_command(spoken)
    if not parsed:
        log.info("大号消息不是 @昵称 指令，忽略: %s", spoken[:80])
        return "非 @昵称 指令，忽略", True

    target, content = parsed
    if NORMALIZE(target) == NORMALIZE(Config.BIG_ACCOUNT_NAME):
        log.warning("拒绝把消息转发给大号自己")
        return "拒绝转发给大号自己", False

    try:
        outbox.send_text(target, content)
        log.info("已代发给 %s", target)
        if Config.COMMAND_ACK:
            try:
                outbox.send_text(Config.BIG_ACCOUNT_NAME, f"已代发给 {target}：{content[:60]}")
            except OutboxError as exc:
                log.warning("回执发送失败: %s", exc)
        return f"已代发给 {target}", True
    except OutboxError as exc:
        log.warning("代发 %s 失败: %s", target, exc)
        if Config.COMMAND_ACK:
            try:
                outbox.send_text(Config.BIG_ACCOUNT_NAME, f"代发给 {target} 失败：{exc}")
            except OutboxError:
                pass
        return f"代发失败：{exc}", False


def process_callback(msg: dict, panel_id: str | None = None) -> None:
    def done(result: str, ok: bool = True) -> None:
        if panel_id:
            activity.finish(panel_id, result, ok)

    sender = str(msg.get("receivedName") or "").strip()
    spoken = str(msg.get("spoken") or "").strip()
    if not sender:
        log.info("忽略无发送者消息: %s", msg)
        return done("无发送者，忽略", False)

    if state.is_duplicate(message_fingerprint(msg), time.time()):
        log.info("重复消息，跳过: %s | %s", sender, spoken[:40])
        return done("重复消息，跳过")

    if NORMALIZE(sender) == NORMALIZE(Config.BIG_ACCOUNT_NAME):
        result, ok = handle_outbound(msg, spoken)
        return done(result, ok)

    if not is_private_chat(msg) and not _bool("ALLOW_GROUP_MESSAGES", False):
        log.info("忽略群聊消息: %s", msg.get("groupName", ""))
        return done("群聊消息，忽略", False)

    result, ok = handle_inbound(msg, sender, spoken)
    return done(result, ok)


# ---------------------------------------------------------------- Flask 路由
app = Flask(__name__)


def token_ok() -> bool:
    if not Config.CALLBACK_TOKEN:
        return True
    token = request.headers.get("X-Callback-Token", "") or request.args.get("token", "")
    return token == Config.CALLBACK_TOKEN


def unauthorized() -> Any:
    return jsonify({"code": -1, "message": "invalid token"}), 403


@app.get("/health")
def health() -> Any:
    return jsonify(
        {
            "ok": True,
            "time": datetime.now().isoformat(timespec="seconds"),
            "token_set": bool(Config.CALLBACK_TOKEN),
            "notify_mode": Config.NOTIFY_MODE,
            "pending": outbox.size(),
            "queued": executor._work_queue.qsize(),  # type: ignore[attr-defined]
        }
    )


@app.post("/callback")
def callback() -> Any:
    """agent APP 识别到消息后直接调用；立即返回，业务在后台线程处理。"""
    if not token_ok():
        return unauthorized()

    payload = request.get_json(silent=True)
    if not isinstance(payload, dict):
        return jsonify({"code": -1, "message": "invalid json"}), 400

    panel_id = activity.add(payload)
    stats.mark_callback()
    executor.submit(process_callback, payload, panel_id)
    return jsonify({"code": 0, "message": "ok"})


@app.get("/commands")
def commands() -> Any:
    """APP 轮询取走待发指令；租约内不会重复下发。"""
    if not token_ok():
        return unauthorized()
    stats.mark_poll()
    limit = max(1, min(request.args.get("limit", default=5, type=int) or 5, 50))
    return jsonify({"code": 0, "commands": outbox.lease(limit)})


@app.post("/commands/ack")
def commands_ack() -> Any:
    """APP 发送成功后确认，服务端把指令从队列移除。"""
    if not token_ok():
        return unauthorized()
    payload = request.get_json(silent=True)
    ids = payload.get("ids", []) if isinstance(payload, dict) else []
    if not isinstance(ids, list):
        return jsonify({"code": -1, "message": "ids must be a list"}), 400
    stats.mark_ack()
    return jsonify({"code": 0, "acked": outbox.ack(ids)})


# ---------------------------------------------------------------- 面板接口（仅本机回环）
def panel_local() -> bool:
    """面板接口不对外暴露：只允许 127.0.0.1 / ::1，且不返回 token 明文。"""
    return request.remote_addr in ("127.0.0.1", "::1", "localhost")


@app.get("/api/panel")
def api_panel() -> Any:
    if not panel_local():
        return jsonify({"code": -1, "message": "panel api is local-only"}), 403
    return jsonify(panel_payload())


@app.post("/api/panel/action")
def api_panel_action() -> Any:
    if not panel_local():
        return jsonify({"code": -1, "message": "panel api is local-only"}), 403
    payload = request.get_json(silent=True)
    if not isinstance(payload, dict):
        return jsonify({"code": -1, "message": "invalid json"}), 400
    action = str(payload.get("action") or "")

    if action == "clear_outbox":
        removed = outbox.clear()
        log.info("面板：已清空待发队列（%d 条）", removed)
        return jsonify({"code": 0, "removed": removed, "message": f"已清空 {removed} 条待发指令"})

    if action == "toggle_auto_reply":
        Config.AUTO_REPLY_ENABLED = not Config.AUTO_REPLY_ENABLED
        state_label = "开启" if Config.AUTO_REPLY_ENABLED else "关闭"
        log.info("面板：自动回复已%s（仅本次运行有效）", state_label)
        return jsonify({"code": 0, "enabled": Config.AUTO_REPLY_ENABLED,
                        "message": f"自动回复已{state_label}（重启后以 .env 为准）"})

    if action == "simulate":
        sender = str(payload.get("sender") or "__面板测试__")
        content = str(payload.get("content") or "面板模拟入站消息")
        msg = {
            "receivedName": sender, "spoken": content, "roomType": 2, "textType": 1,
            "messageId": f"panel-{uuid.uuid4().hex}",
        }
        panel_id = activity.add(msg)
        stats.mark_callback()
        executor.submit(process_callback, msg, panel_id)
        log.info("面板：模拟入站 %s | %s", sender, content[:40])
        return jsonify({"code": 0, "id": panel_id, "message": "已模拟一条入站消息，正在处理"})

    if action == "send":
        to = str(payload.get("to") or "").strip()
        text = str(payload.get("text") or "").strip()
        if not to or not text:
            return jsonify({"code": -1, "message": "to / text 不能为空"}), 400
        try:
            result = outbox.send_text(to, text)
            return jsonify({"code": 0, "id": result["id"], "message": f"已入队 -> {to}"})
        except OutboxError as exc:
            return jsonify({"code": -1, "message": str(exc)}), 400

    return jsonify({"code": -1, "message": f"unknown action: {action}"}), 400


# ---------------------------------------------------------------- CLI
def cmd_serve(args: argparse.Namespace) -> None:
    problems = Config.validate()
    for p in problems:
        log.warning("配置警告: %s", p)
    log.info(
        "服务启动: %s:%s | 待发队列 %s（%d 条）",
        Config.HOST, Config.PORT, Config.OUTBOX_FILE, outbox.size(),
    )
    try:
        from waitress import serve

        serve(app, host=Config.HOST, port=Config.PORT)
    except ImportError:
        log.warning("未安装 waitress，使用 Flask 内置服务器（仅适合调试）")
        app.run(host=Config.HOST, port=Config.PORT, threaded=True)


def cmd_send(args: argparse.Namespace) -> None:
    result = outbox.send_text(args.to, args.text)
    print(f"已加入待发队列 {result['id']} -> {args.to}，等待 APP 取走")


def cmd_pending(args: argparse.Namespace) -> None:
    print(json.dumps(outbox.peek(), ensure_ascii=False, indent=2))


def cmd_panel(args: argparse.Namespace) -> None:
    """命令行打印面板数据，方便不开 GUI 也能体检。"""
    print(json.dumps(panel_payload(), ensure_ascii=False, indent=2))


def _selftest_queue() -> None:
    saved_merge = Config.NOTIFY_MERGE
    try:
        Config.NOTIFY_MERGE = True
        with tempfile.TemporaryDirectory(prefix="wecho-queue-") as tmp:
            box = Outbox(Path(tmp) / "outbox.json")
            created = box.send_text("张三", "你好")
            leased = box.lease(1)
            assert len(leased) == 1 and leased[0]["title"] == "张三", "入队/租约失败"
            assert box.lease(1) == [], "租约内不应重复下发"
            assert box.ack([created["id"]]) == 1, "ack 失败"
            assert box.size() == 0, "ack 后队列应为空"

            # 延迟下发：没到时间 APP 不能取走
            box.send_text("李四", "稍后发", delay_seconds=60)
            assert box.lease(1) == [], "未到下发时间的指令不应被取走"

            # 静默窗口内同一人的多条消息合并成一条
            render = lambda lines: " | ".join(lines)
            first = box.merge_or_add("notify:王五", "大号", "444", render, 60)
            box.merge_or_add("notify:王五", "大号", "555", render, 60)
            last = box.merge_or_add("notify:王五", "大号", "666", render, 60)
            assert first["id"] == last["id"] and last["merged"] == 3, "同窗口消息应合并为一条"
            merged = next(i for i in box.peek() if i["id"] == first["id"])
            assert merged["content"] == "444 | 555 | 666", "合并内容不符"

            # 已被 APP 取走过的项不能再被合并（避免覆盖已发送内容）
            box.send_text("赵六", "已下发", delay_seconds=0)
            taken = box.lease(5)
            assert any(i["title"] == "赵六" for i in taken), "已下发指令缺失"
    finally:
        Config.NOTIFY_MERGE = saved_merge


def _selftest_http() -> None:
    """用 Flask test_client 跑一遍完整入站链路 + 面板接口，不碰真实队列与状态文件。"""
    saved = (
        globals()["outbox"], globals()["state"], globals()["activity"],
        globals()["stats"], globals()["panel_probe"],
        Config.CALLBACK_TOKEN, Config.BIG_ACCOUNT_NAME, Config.AUTO_REPLY_ENABLED,
        Config.AUTO_REPLY_TEXT, Config.NOTIFY_MODE, Config.COMMAND_ACK,
        Config.NOTIFY_DEBOUNCE_SECONDS, Config.NOTIFY_MERGE,
    )

    class FakeProbe:
        def snapshot(self, ttl: float = 10.0) -> dict:
            return {"available": True, "device": "selftest-device", "a11y": True,
                    "notification": True, "awake": True, "detail": "自测"}

    with tempfile.TemporaryDirectory(prefix="wecho-http-") as tmp:
        try:
            globals()["outbox"] = Outbox(Path(tmp) / "outbox.json")
            globals()["state"] = StateStore(Path(tmp) / "state.json")
            globals()["activity"] = ActivityLog(Path(tmp) / "messages.jsonl")
            globals()["stats"] = PanelStats()
            globals()["panel_probe"] = FakeProbe()
            Config.CALLBACK_TOKEN = "selftest-token"
            Config.BIG_ACCOUNT_NAME = "大号"
            Config.AUTO_REPLY_ENABLED = True
            Config.AUTO_REPLY_TEXT = "自动回复"
            Config.NOTIFY_MODE = "none"
            Config.COMMAND_ACK = False
            Config.NOTIFY_DEBOUNCE_SECONDS = 0
            Config.NOTIFY_MERGE = True

            with app.test_client() as c:
                assert c.get("/health").status_code == 200, "/health 异常"
                assert c.get("/commands").status_code == 403, "无 token 应被拒绝"

                resp = c.post(
                    "/callback?token=selftest-token",
                    json={
                        "receivedName": "张三",
                        "spoken": "你好",
                        "roomType": 2,
                        "textType": 1,
                        "messageId": "selftest-inbound-1",
                    },
                )
                assert resp.status_code == 200 and resp.get_json()["code"] == 0, "/callback 异常"

                deadline = time.time() + 3
                while time.time() < deadline and globals()["outbox"].size() == 0:
                    time.sleep(0.05)
                cmds = c.get("/commands?token=selftest-token").get_json()["commands"]
                assert len(cmds) == 1, f"应生成 1 条自动回复指令，实际 {len(cmds)}"
                assert cmds[0]["title"] == "张三" and cmds[0]["content"] == "自动回复", "指令内容不符"

                ack = c.post(
                    "/commands/ack?token=selftest-token",
                    json={"ids": [cmds[0]["id"]]},
                )
                assert ack.get_json()["acked"] == 1, "ack 未生效"
                assert globals()["outbox"].size() == 0, "ack 后队列应为空"

                # 面板接口：状态检查、最近消息、操作按钮
                panel = c.get("/api/panel")
                assert panel.status_code == 200, "/api/panel 异常"
                data = panel.get_json()
                assert data["ok"] and len(data["checks"]) == 9, "状态检查项缺失"
                assert any(m["sender"] == "张三" for m in data["messages"]), "最近消息未记录"
                assert c.get("/api/panel", environ_base={"REMOTE_ADDR": "10.0.0.9"}).status_code == 403, \
                    "面板接口不能对外暴露"

                sim = c.post("/api/panel/action", json={
                    "action": "simulate", "sender": "面板自测", "content": "hi"})
                assert sim.status_code == 200 and sim.get_json()["code"] == 0, "模拟入站失败"
                sim_id = sim.get_json()["id"]
                deadline = time.time() + 3
                hit = None
                while time.time() < deadline:
                    items = globals()["activity"].snapshot()
                    hit = next((i for i in items if i["id"] == sim_id), None)
                    if hit and hit["result"] != "处理中…":
                        break
                    time.sleep(0.05)
                assert hit and hit["result"] != "处理中…", "模拟入站未落处理结果"

                clear = c.post("/api/panel/action", json={"action": "clear_outbox"})
                assert clear.status_code == 200 and clear.get_json()["code"] == 0, "清空队列失败"
                toggle = c.post("/api/panel/action", json={"action": "toggle_auto_reply"})
                assert toggle.status_code == 200 and "enabled" in toggle.get_json(), "切换自动回复失败"

                # 静默聚合：连发 3 条只产生 1 条微信通知，避免逐条拉前台吞掉后续消息
                Config.NOTIFY_MODE = "wechat"
                Config.AUTO_REPLY_ENABLED = False
                Config.NOTIFY_DEBOUNCE_SECONDS = 1
                Config.BIG_ACCOUNT_NAME = "大号"
                globals()["outbox"].clear()
                for i, text in enumerate(("444", "555", "666"), 1):
                    resp = c.post(
                        "/callback?token=selftest-token",
                        json={
                            "receivedName": "贤小哥", "spoken": text, "roomType": 2,
                            "textType": 1, "messageId": f"selftest-agg-{i}",
                        },
                    )
                    assert resp.status_code == 200, "聚合用例回调失败"
                assert c.get("/commands?token=selftest-token").get_json()["commands"] == [], \
                    "静默窗口内不应提前下发指令"

                merged = None
                deadline = time.time() + 4
                while time.time() < deadline:
                    merged = next(
                        (i for i in globals()["outbox"].peek()
                         if i["content"].startswith("【小号")),
                        None,
                    )
                    if merged and "666" in merged["content"]:
                        break
                    time.sleep(0.05)
                assert merged and "3条新消息" in merged["content"], "3 条消息未合并成一条"
                assert all(t in merged["content"] for t in ("444", "555", "666")), "合并内容缺失"
                cmds: list[dict] = []
                deadline = time.time() + 4
                while time.time() < deadline:
                    cmds = c.get("/commands?token=selftest-token").get_json()["commands"]
                    if cmds:
                        break
                    time.sleep(0.05)
                assert len(cmds) == 1 and cmds[0]["id"] == merged["id"], \
                    "静默结束后应只下发 1 条合并指令"
        finally:
            (
                globals()["outbox"], globals()["state"], globals()["activity"],
                globals()["stats"], globals()["panel_probe"],
                Config.CALLBACK_TOKEN, Config.BIG_ACCOUNT_NAME, Config.AUTO_REPLY_ENABLED,
                Config.AUTO_REPLY_TEXT, Config.NOTIFY_MODE, Config.COMMAND_ACK,
                Config.NOTIFY_DEBOUNCE_SECONDS, Config.NOTIFY_MERGE,
            ) = saved


def cmd_selftest(args: argparse.Namespace) -> None:
    cases = [
        ("@张三 你好", ("张三", "你好")),
        ("@张三:你好", ("张三", "你好")),
        ("@张三：多行\n第二行", ("张三", "多行\n第二行")),
        ("普通消息", None),
    ]
    for text, expected in cases:
        got = parse_command(text)
        assert got == expected, f"解析失败: {text} -> {got}, 期望 {expected}"
    assert is_private_chat({"roomType": 2}), "roomType 2 应识别为私聊"
    assert not is_private_chat({"roomType": 1}), "roomType 1 应识别为群聊"

    _selftest_queue()
    _selftest_http()

    print("自测通过：指令解析 / 私聊判定 / 队列入队-租约-ack / 回调全链路（含鉴权） / 面板接口")
    print("配置检查：", Config.validate() or "全部就绪")


def main() -> None:
    parser = argparse.ArgumentParser(description="wechat-echo（微回声）· 小号消息中继服务")
    sub = parser.add_subparsers(dest="command")

    sub.add_parser("serve", help="启动服务（/callback、/commands、/commands/ack、/api/panel）")
    sub.add_parser("selftest", help="本地自测（不联机，不影响真实队列）")
    sub.add_parser("pending", help="查看待发指令队列")
    sub.add_parser("panel", help="打印菜单栏面板数据（状态检查 / 最近消息）")

    p = sub.add_parser("send", help="手动把一条消息加入待发队列")
    p.add_argument("--to", required=True, help="接收人昵称/备注名")
    p.add_argument("--text", required=True, help="发送内容")

    args = parser.parse_args()
    {
        "serve": cmd_serve,
        "selftest": cmd_selftest,
        "pending": cmd_pending,
        "panel": cmd_panel,
        "send": cmd_send,
    }.get(args.command, cmd_serve)(args)


if __name__ == "__main__":
    main()
