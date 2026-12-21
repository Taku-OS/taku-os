# SPDX-License-Identifier: Apache-2.0
from pathlib import Path
import sentencepiece

root = next(Path().glob("sherpa-onnx-x-asr-*/bpe.model")).parent
sp = sentencepiece.SentencePieceProcessor(model_file=str(root/"bpe.model"))
with open("bpe.vocab","w") as out:
    for i in range(sp.get_piece_size()):
        print(sp.id_to_piece(i), sp.get_score(i), sep="\t", file=out)
Path("hotwords.txt").write_text("Taku\n随 记\nSkydive\npanel\ndemo\nbuild\nOKR\n")
