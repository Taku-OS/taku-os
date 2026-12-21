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
