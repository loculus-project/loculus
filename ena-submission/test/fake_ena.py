"""Fake ENA for integration tests and previews, used by the pod if `ena_test_url` is set.

It always accepts submissions and has no state: accessions are derived from the submitted alias or
manifest. So as in ENA, a revised sample keeps its accession, as its alias doesn't change.
The number of segments of an assembly is encoded in the last two digits of its ERZ accession.

Run it with `uvicorn fake_ena:app --app-dir test`
"""

import re
import zlib
from typing import Literal

from fastapi import FastAPI, HTTPException, Request, Response
from fastapi.responses import PlainTextResponse

app = FastAPI()


def number(seed: bytes) -> str:
    return f"{zlib.crc32(seed) % 10**8:08d}"


@app.post("/ena/submit/drop-box/submit")
async def submit(request: Request) -> Response:
    """Projects and samples, see https://ena-docs.readthedocs.io/en/latest/submit/general-guide/programmatic.html"""
    match = re.search(rb'<(PROJECT|SAMPLE)\s[^>]*?alias="([^"]+)"', await request.body())
    if match is None:
        raise HTTPException(status_code=400, detail="No project or sample with an alias found")
    kind, alias = match.groups()
    if kind == b"PROJECT":
        entry = f'<PROJECT accession="PRJEB{number(alias)}" status="PRIVATE" />'
    else:
        entry = (
            f'<SAMPLE accession="ERS{number(alias)}" status="PRIVATE">'
            f'<EXT_ID accession="SAMEA{number(alias)}" type="biosample"/></SAMPLE>'
        )
    receipt = (
        f'<RECEIPT success="true">{entry}<SUBMISSION accession="ERA{number(alias)}" /></RECEIPT>'
    )
    return Response(receipt, media_type="application/xml")


@app.post("/webin-cli/{context}", response_class=PlainTextResponse)
async def webin_cli(context: Literal["genome", "reads"], request: Request, segments: int) -> str:
    """Not an ENA endpoint: takes the manifest and returns the output of webin-cli"""
    manifest_number = number(await request.body())
    accessions = {
        "genome": {"analysis": f"ERZ{manifest_number}{segments:02d}"},
        "reads": {"experiment": f"ERX{manifest_number}", "run": f"ERR{manifest_number}"},
    }
    return "\n".join(
        f"INFO : The following {kind} accession was assigned to the submission: {accession}"
        for kind, accession in accessions[context].items()
    )


@app.get("/ena/submit/report/analysis-process/{erz_accession}")
def analysis_process(erz_accession: str) -> list[dict]:
    digits, segments = erz_accession.removeprefix("ERZ")[:-2], int(erz_accession[-2:])
    return [
        {
            "report": {
                "id": erz_accession,
                "acc": f"chromosomes:OZ{digits}01-OZ{digits}{segments:02d},genome:GCA_{digits}.1",
                "processingStatus": "COMPLETED",
                "processingError": None,
            }
        }
    ]


@app.get("/ena/browser/api/summary/{accession}")
def summary(accession: str) -> dict:  # noqa: ARG001
    """Used to check if an accession exists"""
    return {"total": "1"}
