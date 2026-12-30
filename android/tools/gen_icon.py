from PIL import Image, ImageDraw
import math

def lerp(a,b,t): return tuple(int(a[i]+(b[i]-a[i])*t) for i in range(3))

def draw_icon(size, round_icon=False):
    S = size*4
    img = Image.new('RGBA',(S,S),(0,0,0,0))
    # diagonal gradient deep violet -> indigo -> blue
    top=(43,27,94); mid=(76,55,180); bot=(37,84,196)
    px = img.load()
    for y in range(S):
        for x in range(0,S,4):
            t=(x+y)/(2*S)
            c = lerp(top,mid,t*2) if t<0.5 else lerp(mid,bot,(t-0.5)*2)
            for dx in range(4):
                if x+dx<S: px[x+dx,y]=c+(255,)
    # mask rounded / circle
    mask = Image.new('L',(S,S),0)
    md = ImageDraw.Draw(mask)
    if round_icon:
        md.ellipse([0,0,S-1,S-1],fill=255)
    else:
        md.rounded_rectangle([0,0,S-1,S-1],radius=int(S*0.22),fill=255)
    img.putalpha(mask)
    d = ImageDraw.Draw(img,'RGBA')
    u=S/108.0
    def card(x,y,w,h,r,fill,angle):
        layer=Image.new('RGBA',(S,S),(0,0,0,0))
        ld=ImageDraw.Draw(layer)
        ld.rounded_rectangle([x*u,y*u,(x+w)*u,(y+h)*u],radius=r*u,fill=fill)
        layer=layer.rotate(angle,resample=Image.BICUBIC,center=((x+w/2)*u,(y+h/2)*u))
        img.alpha_composite(layer)
    card(46,22,38,50,9,(139,124,246,140),8)
    card(37,29,38,50,9,(96,140,250,185),4)
    card(27,36,40,50,10,(246,244,255,255),0)
    d=ImageDraw.Draw(img,'RGBA')
    cx,cy=47*u,59*u
    col=(59,46,143,255); lw=max(2,int(2.9*u))
    for r,a0,a1 in ((13,138,42),(9.2,152,28),(5.4,168,12)):
        d.arc([cx-r*u,cy-r*1.18*u,cx+r*u,cy+r*1.18*u],start=a0,end=360+a1,fill=col,width=lw)
    d.arc([cx-2.2*u,cy-3.4*u,cx+2.2*u,cy+2.6*u],start=180,end=360,fill=col,width=lw)
    d.line([cx,cy-0.5*u,cx,cy+8*u],fill=col,width=lw)
    d.ellipse([cx-lw/2,cy+8*u-lw/2,cx+lw/2,cy+8*u+lw/2],fill=col)
    img.putalpha(mask)
    return img.resize((size,size),Image.LANCZOS)

if __name__=='__main__':
    # Legacy bitmap icons (adaptive icon in res/mipmap-anydpi-v26 is primary).
    import os
    for density, size in (('mdpi',48),('hdpi',72),('xhdpi',96),('xxhdpi',144),('xxxhdpi',192)):
        d = os.path.join(os.path.dirname(__file__), '..', 'res', 'mipmap-' + density)
        os.makedirs(d, exist_ok=True)
        draw_icon(size).quantize(colors=128, method=Image.FASTOCTREE).save(os.path.join(d, 'ic_launcher.png'), optimize=True)
        draw_icon(size, True).quantize(colors=128, method=Image.FASTOCTREE).save(os.path.join(d, 'ic_launcher_round.png'), optimize=True)
    print('legacy icons written')
