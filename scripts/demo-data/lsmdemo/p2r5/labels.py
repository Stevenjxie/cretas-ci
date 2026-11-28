"""Prepare isolated label review samples without dispatching vision analysis."""

import hashlib
import json
import uuid
from pathlib import Path
from urllib.parse import urlsplit, urlunsplit
from urllib.request import Request

from PIL import Image, ImageDraw, ImageFont


TASKS = "/label-qc/tasks"
IMAGE_SIZE = (1000, 540)
CHECKED = {"PRODUCT_NAME", "PRODUCTION_DATE", "BATCH_NUMBER"}
CHECKS = ("PRODUCT_NAME", "INGREDIENTS", "SHELF_LIFE", "PRODUCTION_DATE", "BATCH_NUMBER",
          "NET_CONTENT", "STORAGE_CONDITIONS")
MEDIA_HOSTS = {"cretas-media.oss-cn-shanghai.aliyuncs.com", "cretas-media-a.oss-cn-shanghai.aliyuncs.com"}


def sample(path, batch):
    font_path = Path("C:/Windows/Fonts/msyh.ttc")
    font = ImageFont.truetype(str(font_path), 34)
    title = ImageFont.truetype(str(font_path), 54)
    image = Image.new("RGB", IMAGE_SIZE, "#f0eee8")
    draw = ImageDraw.Draw(image)
    draw.rounded_rectangle((40, 36, 960, 500), 24, fill="#ffffff", outline="#363431", width=3)
    draw.rectangle((42, 68, 958, 128), fill="#4e2720")
    draw.text((77, 75), "六膳门 · 标签样张", font=font, fill="#ffffff")
    draw.text((77, 167), batch["sku_name"], font=title, fill="#1c1917")
    draw.text((77, 265), "生产日期   " + batch["production_date"], font=font, fill="#1c1917")
    draw.text((77, 320), "批号   " + batch["batch_number"], font=font, fill="#1c1917")
    draw.text((77, 412), "仅展示审核流程，不作为商品标签", font=font, fill="#6b3b36")
    image.save(path, format="PNG")
    return path.read_bytes()


def redacted_response(value):
    if isinstance(value, list):
        return [redacted_response(item) for item in value]
    if isinstance(value, dict):
        return {name: redacted_response(item) for name, item in value.items()
                if name not in {"imageUrl", "downloadUrl", "signedUrl", "uploadUrl"}}
    return value


def mutate(actor, key, route, body, **options):
    request = actor.request
    actor.request = lambda *args: redacted_response(request(*args))
    try:
        return actor.mutation(key, route, body, **options)
    finally:
        actor.request = request


def attach(actor, task_id, data, key, api_prefix, require, save):
    kind = "QUALITY_CHECK"
    lookup = f"/attachments?entityType={kind}&entityId={task_id}"
    digest = hashlib.sha256(data).hexdigest()
    matches = [row for row in actor.get(lookup) if row.get("fileHash") == digest and row["entityId"] == task_id]
    if not matches:
        target = key + "-object"
        require(target not in actor.chain, "Media write checkpoint requires exact attachment reconciliation")
        meta = {"entityType": kind, "entityId": task_id, "fileName": key + ".png",
                "fileType": "image/png", "fileSize": len(data)}
        try:
            signed = actor.request("POST", api_prefix + "/attachments/upload-url", meta)
        except OSError:
            raise RuntimeError("Scoped attachment grant failed") from None
        upload, stored = urlsplit(signed["uploadUrl"]), urlsplit(signed["fileUrl"])
        task_hash = hashlib.sha256(task_id.encode()).hexdigest()
        prefix = f"/LSMDEMO/attachments/record/{kind}/{task_hash}/"
        require(upload.hostname in MEDIA_HOSTS and upload.hostname == upload.netloc == stored.netloc
                and upload.path == stored.path and upload.path.startswith(prefix)
                and upload.path.endswith("_" + meta["fileName"]) and upload.query and not stored.query
                and not upload.fragment and not stored.fragment and upload.scheme in ("https", "http"),
                "Unexpected label sample storage scope")
        record = {"status": "pending", "sha256": digest, "path": upload.path}
        actor.chain[target] = record
        save(actor.manifest, actor.state)
        uri = urlunsplit(upload._replace(scheme="https"))
        headers = {"Content-Type": "image/png", **signed.get("requiredHeaders", {})}
        try:
            with actor.session.open(Request(uri, data=data, headers=headers, method="PUT"), timeout=25) as response:
                require(response.status in (200, 201), "Unexpected label sample storage status")
        except OSError:
            raise RuntimeError("Label sample media write outcome requires reconciliation") from None
        record["status"] = "confirmed"
        save(actor.manifest, actor.state)
        mutate(actor, key + "-attachment", "/attachments", {**meta, "fileUrl": signed["fileUrl"],
               "fileHash": digest, "fileCategory": "PHOTO", "businessTag": "LABEL_QC_SOURCE",
               "description": "标签审核流程样张，禁止用于训练", "uploadSource": "WEB"}, entity="attachment")
        matches = [row for row in actor.get(lookup) if row.get("fileHash") == digest and row["entityId"] == task_id]
    require(len(matches) == 1, "Exact label sample attachment did not read back")
    return matches[0]["id"], digest


def seed(work, actor, user, db, candidates, pending_sql, api_prefix, origin, require, save, evidence):
    require(len(candidates) == 4 and len({row["batch_id"] for row in candidates}) == 4,
            "Need four distinct demo label batches")
    assets = {}
    for index, batch in enumerate(candidates):
        key = f"LSMDEMO-P2R5-label-{index + 1}"
        require(batch["sku_name"] and len(batch["batch_number"]) <= 100, "Invalid demo label batch")
        assets[key] = sample(work / (key + ".png"), batch)
    if not (work / "label-before.json").exists():
        evidence(work, "label-before", {"counts": actor.get(TASKS + "/status-counts"), "candidates": candidates})
    else:
        previous = json.loads((work / "label-before.json").read_text(encoding="utf-8"))
        require(previous["candidates"] == candidates, "The label cohort changed after backup")
    rows = []
    for index, (key, data) in enumerate(assets.items()):
        batch = candidates[index]
        created = mutate(actor, key + "-task", TASKS, {"productTypeId": batch["sku_id"],
                         "batchNumber": batch["batch_number"], "productionDate": batch["production_date"],
                         "idempotencyKey": key})
        task_id = created["task"]["id"]
        require(str(uuid.UUID(task_id)) == task_id, "Unexpected label task identifier")
        route = f"{TASKS}/{task_id}"
        task = actor.get(route)["task"]
        require(task["id"] == task_id and task["skuCode"] == batch["sku_code"]
                and task["batchNumber"] == batch["batch_number"], "Account did not read back the exact label task")
        attachment, digest = attach(actor, task_id, data, key, api_prefix, require, save)
        photo = mutate(actor, key + "-photo", route + "/photos", {"attachmentId": attachment,
                       "orderIndex": 0, "imageWidth": IMAGE_SIZE[0], "imageHeight": IMAGE_SIZE[1]},
                       entity="label_qc_photo")
        photo_id = photo["id"]
        request = Request(origin + api_prefix + f"/label-qc/photos/{photo_id}/image",
                          headers={"Authorization": "Bearer " + actor.bearer})
        with actor.session.open(request, timeout=20) as response:
            require(response.status == 200 and hashlib.sha256(response.read()).hexdigest() == digest,
                    "The archived label sample image did not read back")
        detail = actor.get(route)
        current = detail["task"]
        require(current["photoCount"] == 1 and [row["id"] for row in detail["photos"]] == [photo_id],
                "The task photo list did not match the registered sample")
        if current["status"] == "UPLOADING":
            changed, = db.rows(pending_sql, {"actor": user["id"], "task": task_id, "photo": photo_id,
                                             "attachment": attachment, "key": key})
            evidence(work, key + "-begin-review", changed)
            current = actor.get(route)["task"]
        require(current["status"] in ("NEEDS_REVIEW", "REVIEWED"), "Unexpected state for manual review")
        if index >= 2:
            if current["status"] == "NEEDS_REVIEW":
                mutate(actor, key + "-review", route + "/review", {
                    "expectedVersion": current["version"], "reviewRequestId": key + "-review",
                    "photos": [{"photoId": photo_id, "annotations": [
                        {"label": "NO_DEFECT", "notes": "样张审核：仅核对 SKU、生产日期和批号"}]}],
                    "labelChecks": {"inboundBatchNumber": batch["batch_number"],
                                    "answers": {check: "PASS" if check in CHECKED else "NOT_APPLICABLE"
                                                for check in CHECKS}},
                }, method="PUT")
                current = actor.get(route)["task"]
            require(current["status"] == "REVIEWED", "Reviewed label did not persist")
            if current["trainingStatus"] != "REJECTED":
                mutate(actor, key + "-no-training", route + "/training-decision", {
                    "approved": False, "expectedVersion": current["version"],
                    "notes": "合成演示样张，不纳入训练集",
                }, method="PUT")
        detail = actor.get(route)
        current = detail["task"]
        expected = "NEEDS_REVIEW" if index < 2 else "REVIEWED"
        require(current["status"] == expected and current["aiCandidateCount"] == 0
                and current["trainingStatus"] != "APPROVED", "Scoped label readback diverged")
        if expected == "REVIEWED":
            require(detail["labelChecks"]["result"] == "PASS" and current["trainingStatus"] == "REJECTED",
                    "Sample review or training exclusion did not persist")
        rows.append({"batch_id": batch["batch_id"], "task_id": task_id, "photo_id": photo_id,
                     "attachment_id": attachment, "sample_sha256": digest, "status": expected,
                     "training_status": current["trainingStatus"]})
        evidence(work, "label-readback", rows)
    return rows
