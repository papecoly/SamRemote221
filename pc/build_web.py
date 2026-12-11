"""Génère pc/web/ à partir de l'interface Android (source unique) + adaptations PC."""
import os, re, shutil
HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(HERE, "..", "app", "src", "main", "assets")
OUT = os.path.join(HERE, "web")
shutil.rmtree(OUT, ignore_errors=True)
shutil.copytree(SRC, OUT)
shutil.copy(os.path.join(HERE, "pc_shim.js"), OUT)
p = os.path.join(OUT, "index.html")
h = open(p, encoding="utf-8").read()
css = """
  /* --- version PC --- */
  #btnVoice,#btnAir,#air,label.chk:has(#volKeys){display:none!important}
  .duo{grid-template-columns:repeat(2,1fr)!important}
  body{padding-top:16px}
  .kbhelp{font-size:11px;color:var(--dim);text-align:center;line-height:1.6;margin-top:6px}
"""
h = h.replace("</style>", css + "</style>", 1)
h = h.replace("<script>", '<script src="pc_shim.js"></script>\n<script>', 1)
h = re.sub(r"(SamRemote 221 v[0-9.]+)</footer>",
           r"\1 · PC</footer>\n<div class=\"kbhelp\">Clavier du PC : flèches · Entrée = OK · ⌫ = Retour · Échap = Quitter · + / − volume · PgUp / PgDn chaîne · M muet · H Smart Hub · 0-9</div>", h)
open(p, "w", encoding="utf-8").write(h)
print("web/ prêt :", sorted(os.listdir(OUT)))
