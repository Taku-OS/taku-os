# OpenRouter comparison, 2026-12-21

Run `python3 system/suiji/bench/compare.py` manually. It uses a local key,
charges the account for 20 completions, and only accepts five hard-coded
fictional Mandarin fixtures. No device or journal access. Each fixture has
four short lines. Cases cover an undecided demo, corrected delivery date,
purchase cap, disputed assignment and a bug that stopped reproducing.

After an exploratory run, the final prompt requested neutral titles, no
names and only the latest confirmed status. Each model had five successful
requests. Times are wall-clock medians from this Mac through the complete
non-streamed response. Costs are mean USD from OpenRouter usage.cost for these
short inputs, including reasoning. They do not estimate long real meetings.

| Model | Host | Median | USD per fixture | Issues in final run |
| --- | --- | ---: | ---: | --- |
| google/gemini-3.1-flash-lite | Google AI Studio | 1.034 s | 0.00013030 | One citation set omitted the question establishing the original delivery plan. |
| openai/gpt-oss-120b | Cerebras | 1.055 s | 0.00030073 | Treated a proposed demo order as chosen and an unconfirmed fix as unresolved. |
| deepseek/deepseek-v4-flash-0731 | Wafer | 1.255 s | 0.00002336 | Added a meeting to a plan to ask again next time. |
| qwen/qwen3.6-flash | Alibaba | 1.515 s | 0.00010474 | Changed an offer to provide an old version into a claim it was provided. Used a name. |

Selected Gemini 3.1 Flash-Lite. It preserved the distinctions between a
proposal and a decision, an offer and delivery, and non-reproduction and a
confirmed fix. The app validates shape, lengths and citation bounds. It
cannot prove that every claim follows from the lines. The note links to
the transcript for review.

## Owner's change, later on 2026-12-21

The owner asked for a Gemini 4 model, then chose Gemini Helium after a second
run of the same five fixtures, one model at a time (so times are not comparable
with the table above, which ran four models side by side).

| Model | Median | USD per fixture | Result |
| --- | ---: | ---: | --- |
| google/gemini-3.1-flash-lite | 1.38 s | 0.00013 | 5 of 5 |
| google/gemini-helium (minimal reasoning) | 2.2–2.5 s | 0.0008 | 5 of 5, gists keep more of the conditions |
| google/gemini-4-hydrogen (minimal) | 4.2 s | 0.0042 | 1 of 5 within 512 tokens |
| google/gemini-4-neon (minimal) | 7.3 s | 0.0082 | 1 of 5 within 512 tokens |

Helium returns HTTP 400 with reasoning effort `none`; the app sends `minimal`.
The app now uses Helium. Same caveat: five short invented conversations.
