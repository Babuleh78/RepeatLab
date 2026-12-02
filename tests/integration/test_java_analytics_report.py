"""Verify the standalone report and its provenance through the packaged Java CLI."""

import hashlib
import json
import subprocess
from html.parser import HTMLParser
from pathlib import Path
from zipfile import ZipFile

import pytest
from test_java_cleaning import synthetic
from test_java_cohorts import document, sha256
from test_java_ingestion import JAR, java_command

FROM = "2020-01-01T00:00:00"
UNTIL = "2020-03-10T00:00:00"
RETRIEVED = "2021-01-15"
WORKBOOK = "private-workbook-marker.xlsx"
INVOICE = "invoice-private-marker"
BUYER = "buyer-private-marker"
STOCK = "stock-private-marker"
FIGURES = {"sales", "cancellations", "missing-id", "repeats", "cohorts", "concentration"}
PUBLISHED = {"report.html", "data_card.json", "manifest.json", "run.json"}


class FigureTables(HTMLParser):
    """Read the chart's text alternative as a reader would, including nested markup."""

    def __init__(self, path: Path) -> None:
        super().__init__()
        self.tables: dict[str, list[tuple[str, ...]]] = {}
        self.captions: dict[str, str] = {}
        self.figure: str | None = None
        self.row: list[str] | None = None
        self.text: list[str] | None = None
        self.feed(path.read_text(encoding="utf-8"))
        self.close()

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        if tag == "figure":
            self.figure = dict(attrs)["id"]
            assert self.figure and self.figure not in self.tables
            self.tables[self.figure] = []
        elif self.figure and tag == "tr":
            self.row = []
        elif self.figure and tag in {"td", "th", "figcaption"}:
            self.text = []

    def handle_data(self, data: str) -> None:
        if self.text is not None:
            self.text.append(data)

    def handle_endtag(self, tag: str) -> None:
        if self.figure is None:
            return
        if self.text is not None and tag in {"td", "th", "figcaption"}:
            value = " ".join("".join(self.text).split())
            if tag == "figcaption":
                self.captions[self.figure] = value
            elif self.row is not None:
                self.row.append(value)
            self.text = None
        elif tag == "tr" and self.row is not None:
            self.tables[self.figure].append(tuple(self.row))
            self.row = None
        elif tag == "figure":
            self.figure = None


def cli(*args: str | Path) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [java_command(), "-jar", str(JAR), *map(str, args)],
        capture_output=True,
        text=True,
        encoding="utf-8",
        timeout=90,
        check=False,
    )


def ingest(directory: Path, rows: list[tuple[str, str, str, str, str, str]]) -> Path:
    source = synthetic(directory / WORKBOOK, rows)
    (directory / "config.json").write_text(
        json.dumps({"policy_version": "clean-v1", "service_codes": ["SERVICE"]}),
        encoding="utf-8",
    )
    raw = directory / "raw"
    result = cli("ingest", "--input", source, "--output", raw)
    assert result.returncode in (0, 2), result.stderr
    return raw


def report(
    raw: Path,
    output: Path,
    *,
    start: str = FROM,
    end: str = UNTIL,
    source: str = "synthetic",
    retrieved: str = RETRIEVED,
) -> subprocess.CompletedProcess[str]:
    return cli(
        "analytics-report",
        "--input",
        raw,
        "--config",
        raw.parent / "config.json",
        "--observed-from",
        start,
        "--observed-until",
        end,
        "--source",
        source,
        "--retrieved-on",
        retrieved,
        "--output",
        output,
    )


def test_period_filter_precedes_invoice_checks_and_report_reconciles(tmp_path: Path) -> None:
    raw = ingest(
        tmp_path,
        [
            (INVOICE, STOCK, "bad", "2019-12-31T23:59:59", "50", "other"),
            (INVOICE, STOCK, "2", FROM, "3", BUYER),
            (INVOICE, "P2", "1", FROM, "0.335", BUYER),
            (INVOICE, "SERVICE", "1", FROM, "700", BUYER),
            ("SECOND", STOCK, "1", "2020-01-15", "5", BUYER),
            ("ANON", STOCK, "1", "2020-01-15", "20", ""),
            ("C-RETURN", STOCK, "-1", "2020-01-16", "7", ""),
            ("LATE", STOCK, "1", "2020-02-28", "2", "late-buyer"),
            ("DAMAGED", STOCK, "1", FROM, "75", BUYER),
            ("DAMAGED", STOCK, "bad", FROM, "75", BUYER),
            (INVOICE, STOCK, "bad", UNTIL, "60", "other"),
            (INVOICE, STOCK, "1", "not-a-date", "80", "other"),
        ],
    )
    first, second = tmp_path / "first", tmp_path / "second"
    for output in (first, second):
        result = report(raw, output)
        assert result.returncode == 2, result.stderr
        assert {file.name for file in output.iterdir()} == PUBLISHED

    card = document(first / "data_card.json")
    assert card["source_kind"] == "synthetic"
    assert card["retrieved_on"] == RETRIEVED
    assert card["source_sha256"] == sha256(tmp_path / WORKBOOK)
    assert (card["observed_from"], card["observed_until"]) == (FROM, UNTIL)
    (sheet,) = card["workbook"]["sheets"]
    assert set(sheet) == {
        "index",
        "physical_rows",
        "data_rows",
        "header_rows",
        "empty_rows",
        "absent_rows",
        "schema",
    }
    assert (sheet["index"], sheet["data_rows"], sheet["header_rows"]) == (1, 12, 1)
    counts = card["counts"]
    expected = {
        "source_data_rows": 12,
        "before_period_rows": 1,
        "after_period_rows": 1,
        "undated_rows": 1,
        "in_period_rows": 9,
        "quarantined_rows": 2,
        "service_rows": 1,
        "product_rows": 6,
        "sale_orders": 4,
        "cancellation_orders": 1,
        "missing_customer_rows": 2,
    }
    assert {key: counts[key] for key in expected} == expected

    reader = FigureTables(first / "report.html")
    assert reader.tables.keys() == reader.captions.keys() == FIGURES
    assert all(reader.captions.values())
    tables = reader.tables
    assert ("2020-01", "31,335", "3", "4", "1") in tables["sales"]
    assert ("2020-01", "7", "1", "1", "0") in tables["cancellations"]
    assert any(
        "1 / 4" in " ".join(row) and "20 / 31,335" in " ".join(row) for row in tables["missing-id"]
    )
    # Only the January buyer has completed the 30/60-day observation windows.
    for horizon, fraction in [("30", "1 / 1"), ("60", "1 / 1"), ("90", "н/д")]:
        assert any(row[0].split()[0] == horizon and fraction in row[1] for row in tables["repeats"])
    january = next(row for row in tables["cohorts"] if row[0].startswith("2020-01"))
    assert "1 / 1" in january[1] and "0 / 1" in january[2] and january[3] == "н/д"
    # Sales are gross of cancellations; anonymous sales only enter the second denominator.
    assert len(tables["concentration"][1:]) == 3
    for row in tables["concentration"][1:]:
        assert "11,335 / 13,335" in " ".join(row)
        assert "11,335 / 33,335" in " ".join(row)

    content = b"\n".join((first / artifact).read_bytes() for artifact in sorted(PUBLISHED))
    for marker in (INVOICE, STOCK, BUYER, WORKBOOK, tmp_path.name, "SERVICE"):
        assert marker.encode() not in content
    manifest = document(first / "manifest.json")
    assert manifest["artifacts"] == {
        n: sha256(first / n) for n in ("report.html", "data_card.json")
    }
    sql = manifest["sql_sha256"]
    assert {
        "monthly_activity.sql",
        "missing_customer.sql",
        "repeat_rates.sql",
        "cohort_activity.sql",
        "sales_concentration.sql",
    } == sql.keys()
    with ZipFile(JAR) as jar:
        assert sql == {name: hashlib.sha256(jar.read(f"sql/{name}")).hexdigest() for name in sql}
    for name in ("report.html", "data_card.json", "manifest.json"):
        assert (first / name).read_bytes() == (second / name).read_bytes()
    original = {name: sha256(first / name) for name in PUBLISHED}
    assert report(raw, first).returncode == 1
    assert {file.name: sha256(file) for file in first.iterdir()} == original


def test_empty_period_preserves_zero_counts_and_unavailable_rates(tmp_path: Path) -> None:
    raw = ingest(tmp_path, [("AFTER", STOCK, "1", UNTIL, "100", BUYER)])
    output = tmp_path / "empty"
    result = report(raw, output)
    assert result.returncode == 0, result.stderr
    card = document(output / "data_card.json")
    assert card["counts"]["in_period_rows"] == card["counts"]["sale_orders"] == 0
    tables = FigureTables(output / "report.html").tables
    assert tables.keys() == FIGURES
    for horizon in ("30", "60", "90"):
        assert any(row[0].split()[0] == horizon and "н/д" in row[1] for row in tables["repeats"])


def test_gbp_display_keeps_exact_amounts_and_duplicate_lines(tmp_path: Path) -> None:
    raw = ingest(
        tmp_path,
        [(INVOICE, STOCK, "1", FROM, price, BUYER) for price in ("3.333", "3.3330")],
    )
    output = tmp_path / "gbp"
    result = report(raw, output, source="uci-online-retail-ii")
    assert result.returncode == 0, result.stderr
    card = document(output / "data_card.json")
    assert card["counts"]["possible_duplicate_excess_product_rows"] == 1
    assert card["counts"]["product_rows"] == 2
    assert card["source"]["license"] == "CC BY 4.0"
    html = output / "report.html"
    assert "6,67 GBP" in html.read_text(encoding="utf-8")
    assert any("6,666" in row for row in FigureTables(html).tables["sales"])


@pytest.fixture(scope="module")
def valid_raw(tmp_path_factory: pytest.TempPathFactory) -> Path:
    return ingest(tmp_path_factory.mktemp("valid-raw"), [("SYN", STOCK, "1", FROM, "1", BUYER)])


@pytest.mark.parametrize(
    "start,end,source,retrieved",
    [
        (UNTIL, FROM, "synthetic", RETRIEVED),
        (FROM, FROM, "synthetic", RETRIEVED),
        (FROM, UNTIL, "unknown-source", RETRIEVED),
        (FROM, UNTIL, "synthetic", "2020-02-30"),
    ],
)
def test_invalid_arguments_rejected_before_publication(
    valid_raw: Path, tmp_path: Path, start: str, end: str, source: str, retrieved: str
) -> None:
    output = tmp_path / "invalid"
    result = report(valid_raw, output, start=start, end=end, source=source, retrieved=retrieved)
    assert result.returncode == 64, result.stderr
    assert not output.exists()


@pytest.mark.parametrize("damage_input", [True, False], ids=["corrupt-input", "sql-range"])
def test_failure_discards_private_artifacts(tmp_path: Path, damage_input: bool) -> None:
    price = "2" if damage_input else "1E-39"
    raw = ingest(tmp_path, [(INVOICE, STOCK, "1", FROM, price, BUYER)])
    transactions = raw / "raw_transactions.jsonl"
    if damage_input:
        with transactions.open("ab") as stream:
            stream.write(b"\n")
    before = sha256(transactions)
    output = tmp_path / "failed"
    result = report(raw, output)
    assert result.returncode == 1, result.stderr
    assert {p.name for p in output.iterdir()} == {"fatal.json"}
    diagnostic = (output / "fatal.json").read_text(encoding="utf-8") + result.stdout + result.stderr
    for marker in (INVOICE, STOCK, BUYER, WORKBOOK, tmp_path.name):
        assert marker not in diagnostic
    assert sha256(transactions) == before
