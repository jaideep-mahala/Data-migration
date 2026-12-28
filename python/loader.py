#!/usr/bin/env python3
"""Migrate Zoho CRM Accounts, Contacts, and Deals into MongoDB."""

from __future__ import annotations

import json
import os
import sys
from datetime import date, datetime, time, timedelta, timezone
from decimal import Decimal
from typing import Any
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import Request, urlopen
from zoneinfo import ZoneInfo

from bson.decimal128 import Decimal128
from pymongo import MongoClient, ReplaceOne


ZOHO_TOKEN_URL = "https://accounts.zoho.in/oauth/v2/token"
ZOHO_API_URL = "https://www.zohoapis.in/crm/v8"
MONGODB_URL = "mongodb://127.0.0.1:27017"
DATABASE_NAME = "nimbudesk"

MODULES = (
    (
        "Accounts",
        "companies",
        "Account_Name,Website,Billing_City,Description,Modified_Time",
    ),
    (
        "Contacts",
        "contacts",
        "First_Name,Last_Name,Email,Phone,Account_Name,Description,Modified_Time",
    ),
    (
        "Deals",
        "deals",
        "Deal_Name,Stage,Amount,Closing_Date,Account_Name,Contact_Name,Description,Modified_Time",
    ),
)


def required_env(name: str) -> str:
    value = os.getenv(name)
    if value is None or not value.strip():
        raise RuntimeError(f"Set {name}")
    return value.strip()


def http_request(request: Request) -> tuple[int, bytes]:
    try:
        with urlopen(request, timeout=60) as response:
            return response.status, response.read()
    except HTTPError as error:
        if error.code in (204, 304):
            return error.code, error.read()
        body = error.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"HTTP {error.code}: {body}") from error


def access_token() -> str:
    body = urlencode(
        {
            "grant_type": "refresh_token",
            "client_id": required_env("ZOHO_CLIENT_ID"),
            "client_secret": required_env("ZOHO_CLIENT_SECRET"),
            "refresh_token": required_env("ZOHO_REFRESH_TOKEN"),
        }
    ).encode("ascii")
    request = Request(
        ZOHO_TOKEN_URL,
        data=body,
        headers={"Content-Type": "application/x-www-form-urlencoded"},
        method="POST",
    )
    _, response_body = http_request(request)
    response = json_loads(response_body)
    token = response.get("access_token")
    if not token:
        raise RuntimeError(f"Token error: {response.get('error')}")
    return token


def json_loads(value: bytes) -> dict[str, Any]:
    return json.loads(value)


def transform(source: dict[str, Any]) -> dict[str, Any]:
    record_id = source.get("id")
    if record_id is None:
        raise ValueError("Zoho record is missing its id")

    output = {"_id": record_id}
    for key, value in source.items():
        if key == "id" or key.startswith("$"):
            continue

        if key == "Account_Name" and not isinstance(value, str):
            output["company_id"] = reference_id(value)
        elif key == "Account_Name":
            output["name"] = value
        elif key == "Contact_Name":
            output["contact_id"] = reference_id(value)
        elif key == "Amount" and value is not None:
            output["amount"] = Decimal128(Decimal(str(value)))
        elif key == "Closing_Date" and value is not None:
            parsed = date.fromisoformat(value)
            output["closing_date"] = datetime.combine(
                parsed, time.min, tzinfo=timezone.utc
            )
        elif key == "Modified_Time" and value is not None:
            modified = datetime.fromisoformat(value.replace("Z", "+00:00"))
            output["modified_time"] = modified.astimezone(timezone.utc)
        else:
            output[key.lower()] = value
    return output


def reference_id(value: object) -> str | None:
    return value.get("id") if isinstance(value, dict) else None


def load(
    db: Any,
    token: str,
    since: str | None,
    module: str,
    collection: str,
    fields: str,
) -> None:
    target = db[collection]
    page_token = None
    total = 0

    while True:
        query = {"fields": fields, "per_page": 25}
        if page_token is not None:
            query["page_token"] = page_token
        request = Request(
            f"{ZOHO_API_URL}/{module}?{urlencode(query)}",
            headers={"Authorization": f"Zoho-oauthtoken {token}"},
        )
        if since is not None:
            request.add_header("If-Modified-Since", since)

        status, response_body = http_request(request)
        if status in (204, 304):
            break
        if status != 200:
            raise RuntimeError(
                f"{module}: HTTP {status}: "
                f"{response_body.decode('utf-8', errors='replace')}"
            )

        page = json_loads(response_body)
        records = page.get("data", [])
        operations = []
        for source in records:
            record = transform(source)
            operations.append(
                ReplaceOne({"_id": record["_id"]}, record, upsert=True)
            )
        if operations:
            target.bulk_write(operations, ordered=True)
        total += len(operations)

        info = page.get("info") or {}
        page_token = info.get("next_page_token") if info.get("more_records") else None
        if page_token is None:
            break

    print(f"{module} loaded: {total}")


def ids(db, collection: str) -> set[str]:
    return {record["_id"] for record in db[collection].find({}, {"_id": 1})}


def reconcile(db) -> None:
    companies = ids(db, "companies")
    contacts = ids(db, "contacts")
    total = Decimal(0)
    won = Decimal(0)
    broken_links = 0
    deal_count = 0

    for contact in db["contacts"].find({}, {"company_id": 1}):
        if contact.get("company_id") not in companies:
            broken_links += 1

    deal_fields = {
        "company_id": 1,
        "contact_id": 1,
        "amount": 1,
        "stage": 1,
    }
    for deal in db["deals"].find({}, deal_fields):
        deal_count += 1
        if deal.get("company_id") not in companies:
            broken_links += 1
        if deal.get("contact_id") not in contacts:
            broken_links += 1
        amount = deal.get("amount")
        if amount is None:
            continue
        value = (
            amount.to_decimal()
            if isinstance(amount, Decimal128)
            else Decimal(str(amount))
        )
        total += value
        if deal.get("stage") == "Closed Won":
            won += value

    print(
        f"In MongoDB: {len(companies)} companies, {len(contacts)} contacts, "
        f"{deal_count} deals"
    )
    print(f"Deal total: {total} | Closed Won: {won}")
    print(f"Broken links: {broken_links}")


def main() -> None:
    token = access_token()
    with MongoClient(MONGODB_URL) as client:
        db = client[DATABASE_NAME]
        state = db["sync_state"]
        previous = state.find_one({"_id": "zoho"})
        since = previous.get("since") if previous else None
        next_since = (
            datetime.now(ZoneInfo("Asia/Kolkata")) - timedelta(minutes=5)
        ).replace(microsecond=0).isoformat()
        print("Full load" if since is None else f"Changes since {since}")

        for module, collection, fields in MODULES:
            load(db, token, since, module, collection, fields)

        state.replace_one(
            {"_id": "zoho"}, {"_id": "zoho", "since": next_since}, upsert=True
        )
        reconcile(db)


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print(f"Migration failed: {error}", file=sys.stderr)
        raise
