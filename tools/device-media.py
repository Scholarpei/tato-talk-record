"""Build public fixture variants for android-session -Mode mediaBench."""
from pathlib import Path
from subprocess import run

root = Path(__file__).resolve().parents[1] / '.work' / 'device-media'
root.mkdir(parents=True, exist_ok=True)
for name, url in [('flower', 'https://interactive-examples.mdn.mozilla.net/media/cc0-videos/flower.mp4'),
                  ('sintel', 'https://media.w3.org/2010/05/sintel/trailer.mp4')]:
    run(['curl.exe', '-fLsS', url, '-o', root / (name + '.mp4')], check=True)


def encode(name, *args):
    run(['ffmpeg', '-loglevel', 'error', '-y', *args, '-an', '-c:v', 'libx264', '-preset', 'veryfast',
         '-g', '10', '-movflags', '+faststart', name + '.mp4'], cwd=root, check=True)


for name, effect in [('base', 'null'), ('recode', 'null'), ('watermark', 'drawbox=x=10:y=10:w=130:h=48:color=white@0.8:t=fill'),
                     ('crop', 'crop=iw*0.9:ih*0.9')]:
    encode(name, '-i', 'flower.mp4', '-vf', effect, '-crf', '33' if name == 'recode' else '19')
encode('different', '-ss', '15', '-i', 'sintel.mp4', '-t', '5')
encode('collection', '-i', 'flower.mp4', '-ss', '15', '-i', 'sintel.mp4', '-filter_complex',
       '[0:v]scale=640:360,setsar=1,fps=25[a];[1:v]scale=640:360,setsar=1,fps=25[b];[a][b]concat=n=2:v=1:a=0', '-t', '10')
encode('movie', '-stream_loop', '6', '-i', 'flower.mp4', '-t', '32', '-b:v', '4000k')
