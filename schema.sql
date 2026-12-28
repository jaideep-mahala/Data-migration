CREATE TABLE companies (
    id            TEXT PRIMARY KEY,          -- same Zoho ID as MongoDB _id
    name          TEXT NOT NULL,
    website       TEXT,
    billing_city  TEXT,
    description   TEXT,
    modified_time TIMESTAMPTZ
);

CREATE TABLE contacts (
    id            TEXT PRIMARY KEY,
    company_id    TEXT NOT NULL REFERENCES companies(id),
    first_name    TEXT,
    last_name     TEXT NOT NULL,
    email         TEXT UNIQUE,
    phone         TEXT,
    description   TEXT,
    modified_time TIMESTAMPTZ
);

CREATE TABLE deals (
    id            TEXT PRIMARY KEY,
    company_id    TEXT NOT NULL REFERENCES companies(id),
    contact_id    TEXT NOT NULL REFERENCES contacts(id),
    deal_name     TEXT NOT NULL,
    stage         TEXT NOT NULL,
    amount        NUMERIC(12,2) CHECK (amount >= 0),  -- exact type for money
    closing_date  DATE,
    description   TEXT,
    modified_time TIMESTAMPTZ
);