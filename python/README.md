# Zoho RMS to MongoDB loader (Python)

This folder contains a Python implementation of the Java loader. It loads Zoho
CRM Accounts, Contacts, and Deals into the `nimbudesk` MongoDB database,
upserts records by Zoho ID, tracks the successful sync watermark in
`sync_state`, and reports reconciliation totals.

## Requirements

- Python 3.10+
- MongoDB listening at `mongodb://127.0.0.1:27017`
- Zoho CRM API access and a refresh token

Install dependencies from this folder:

```shell
python -m pip install -r requirements.txt
```

Set `ZOHO_CLIENT_ID`, `ZOHO_CLIENT_SECRET`, and `ZOHO_REFRESH_TOKEN`, then run:

```shell
python loader.py
```

The loader uses the India Zoho endpoints, matching the Java implementation.
It stores Zoho IDs as MongoDB `_id` values, maps references to `company_id`
and `contact_id`, converts deal amounts to BSON Decimal128, and stores closing
dates as UTC midnight BSON dates.
