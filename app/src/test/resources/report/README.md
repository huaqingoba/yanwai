These fixtures pin the two renderers independently of live model output.

- `report-fixture.json`: fixed report metadata, evidence IDs and local statistics; all golden renders use UTC.
- `classic-{standalone,light,dark}.html`: exact `ReportHtml.render` output captured before this change from the compiled renderer at `449b49b`, whose `ReportHtml.kt` SHA-256 is `98c27f0af3f10250be9ef32afa7cb9d53499ca1db94306a534d0c14f2c54f457`.
- `wrapped-reference.css`: the complete upstream `<style>` from `/workspace/yanwai-ref/scripts_generate_html_report.py`, with Python's doubled braces decoded. The test allows only the required system-font replacement in this stylesheet. Width and safe-area overrides live in a separate stylesheet.

The upstream template is MIT licensed, copyright (c) 2026 她不一样. The full notice is in `src/main/assets/report/SheLoveMe-LICENSE.txt` and in each rendered wrapped HTML document.
