package fi.dy.masa.litematica.gui.thumbnail;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.function.BooleanSupplier;
import fi.dy.masa.litematica.gui.thumbnail.PreviewAtlas.Faces;
import net.minecraft.nbt.*;
import fi.dy.masa.litematica.schematic.LitematicReader;
import fi.dy.masa.litematica.schematic.container.PackedWords;
import fi.dy.masa.malilib.util.data.tag.converter.DataConverterNbt;

/** Orthographic voxel DDA. Keep each region packed and compare hits in world space. */
final class JavaPreview {
    static final int SIDE = 192;
    static final double S = Math.sin(Math.toRadians(40)), C = Math.cos(Math.toRadians(40));
    static final double T = 0.5, H = Math.sqrt(1 - T*T);
    static final double X = S*H, Y = T, Z = C*H;
    record Region(int x, int y, int z, int w, int h, int d, int bits, Faces[] colors, PackedWords words) {
        Faces at(int u, int v, int k) {
            long bit = (((long)v*d + k)*w + u)*bits;
            int i = (int)(bit >>> 6), offset = (int)(bit & 63);
            long id = words.get(i) >>> offset;
            if (offset + bits > 64) id |= words.get(i+1) << (64-offset);
            int index = (int)id & ((1 << bits)-1);
            return index < colors.length ? colors[index] : null;
        }
    }

    private static Region region(CompoundTag tag, PackedWords data, PreviewAtlas atlas, java.util.Map<String,Faces> paletteCache) throws IOException {
        var p = tag.getCompoundOrEmpty("Position");
        var size = tag.getCompoundOrEmpty("Size");
        int w = size.getIntOr("x",0), h = size.getIntOr("y",0), d = size.getIntOr("z",0);
        int x = Math.addExact(p.getIntOr("x",0), Math.min(0, w+1));
        int y = Math.addExact(p.getIntOr("y",0), Math.min(0, h+1));
        int z = Math.addExact(p.getIntOr("z",0), Math.min(0, d+1));
        w = Math.absExact(w); h = Math.absExact(h); d = Math.absExact(d);
        var palette = tag.getListOrEmpty("BlockStatePalette");
        if (palette.isEmpty() || w == 0 || h == 0 || d == 0) return null;
        int bits = Math.max(2, 32 - Integer.numberOfLeadingZeros(palette.size()-1));
        if (data == null) return null;
        long length = Math.multiplyExact(Math.multiplyExact((long)w*h,d),bits);
        if (length > 64L*data.length()) throw new IOException("Truncated BlockStates");
        Faces[] colors = new Faces[palette.size()];
        for (int i=0; i<colors.length; i++)
            colors[i] = paletteCache.computeIfAbsent(palette.getCompoundOrEmpty(i).getStringOr("Name","minecraft:air"), atlas::lookup);
        return new Region(x,y,z,w,h,d,bits,colors,data);
    }

    static byte[] render(Path file, BooleanSupplier cancelled, PreviewAtlas atlas) throws IOException {
        return render(file, cancelled, atlas, SIDE);
    }

    static byte[] render(Path file, BooleanSupplier cancelled, PreviewAtlas atlas, int side) throws IOException {
        var input = LitematicReader.preview(file);
        var frame = prepare(input, cancelled, atlas, side);
        return frame == null ? null : draw(frame, cancelled);
    }

    record Frame(ArrayList<Region> regions, int side, double centerX, double centerY, double scale, int mip) {}

    static Frame prepare(LitematicReader.Preview input, BooleanSupplier cancelled, PreviewAtlas atlas, int side) throws IOException {
        var regions = new ArrayList<Region>();
        var paletteCache = new java.util.HashMap<String,Faces>();
        double left = Double.POSITIVE_INFINITY, top = left, right = -left, bottom = -top;
        for (String name : input.regions().getKeys()) {
            if (cancelled.getAsBoolean()) return null;
            var r = region(DataConverterNbt.toVanillaCompound(input.regions().getCompound(name)), input.words().get(name), atlas, paletteCache);
            if (r == null) continue;
            regions.add(r);
            left = Math.min(left, C*r.x - S*(r.z+(double)r.d));
            right = Math.max(right, C*(r.x+(double)r.w) - S*r.z);
            top = Math.min(top, T*(S*r.x + C*r.z) - H*(r.y+(double)r.h));
            bottom = Math.max(bottom, T*(S*(r.x+(double)r.w) + C*(r.z+(double)r.d)) - H*r.y);
        }
        if (regions.isEmpty()) throw new IOException("No schematic regions");
        double scale = Math.max(right-left,bottom-top)/(side-8);
        int mip = Integer.highestOneBit(Math.clamp((int)(1.0/scale), 1, 16));
        return new Frame(regions,side,(left+right)*.5,(top+bottom)*.5,scale,mip);
    }

    static byte[] draw(Frame frame, BooleanSupplier cancelled) {
        int side = frame.side, mip = frame.mip;
        double scale = frame.scale;
        double[] depth = new double[side*side];
        Arrays.fill(depth, Double.NEGATIVE_INFINITY);
        byte[] rgba = new byte[4*depth.length];
        boolean hit = false;
        for (var r : frame.regions) {
            // Restrict rays to the projected bounds of each subregion.
            int x0 = Math.max(0, (int)((C*r.x-S*(r.z+(double)r.d)-frame.centerX)/scale+side/2));
            int x1 = Math.min(side, 1+(int)((C*(r.x+(double)r.w)-S*r.z-frame.centerX)/scale+side/2));
            int y0 = Math.max(0, (int)((T*(S*r.x+C*r.z)-H*(r.y+(double)r.h)-frame.centerY)/scale+side/2));
            int y1 = Math.min(side, 1+(int)((T*(S*(r.x+(double)r.w)+C*(r.z+(double)r.d))-H*r.y-frame.centerY)/scale+side/2));
            for (int py=y0; py<y1; py++) {
                if (cancelled.getAsBoolean()) return null;
                double b = frame.centerY + (py+0.5-side/2)*scale;
                for (int px=x0; px<x1; px++) {
                    double a = frame.centerX + (px+0.5-side/2)*scale;
                    hit |= trace(r, a*C+b*T*S-r.x, -b*H-r.y, -a*S+b*T*C-r.z, py*side+px, depth, rgba, mip, X,Y,Z,Double.POSITIVE_INFINITY);
                }
            }
        }
        return hit ? rgba : null;
    }

    // A ray is origin + t*(X,Y,Z), travelling from large t towards smaller t.
    static boolean trace(Region r, double x, double y, double z, int pixel, double[] depth, byte[] rgba, int mip, double dx, double dy, double dz, double limit) {
        int sx=dx>0?1:-1, sy=dy>0?1:-1, sz=dz>0?1:-1;
        double tx=((sx>0?r.w:0)-x)/dx, ty=((sy>0?r.h:0)-y)/dy, tz=((sz>0?r.d:0)-z)/dz;
        double t = Math.min(tx, Math.min(ty,tz));
        if (t <= depth[pixel] || t <= Math.max(((sx>0?0:r.w)-x)/dx,
                Math.max(((sy>0?0:r.h)-y)/dy,((sz>0?0:r.d)-z)/dz))) return false;
        int u = Math.clamp((int)(x+t*dx),0,r.w-1);
        int v = Math.clamp((int)(y+t*dy),0,r.h-1);
        int k = Math.clamp((int)(z+t*dz),0,r.d-1);
        int shade = t == ty ? 256 : t == tx ? 180 : 216;
        tx = (u+(sx<0?1:0)-x)/dx; ty = (v+(sy<0?1:0)-y)/dy; tz = (k+(sz<0?1:0)-z)/dz;
        PreviewAtlas.Faces previous=null;
        while (u>=0 && v>=0 && k>=0 && u<r.w && v<r.h && k<r.d && t > depth[pixel]) {
            var material = r.at(u,v,k);
            boolean surface=t<limit && material!=null && (material!=previous || !(material.top().glass() || material.top().translucent()));
            previous=material;
            if (surface) {
                int size=material.top().glass()?16:mip;
                double fx = x+t*dx-u, fy = y+t*dy-v, fz = z+t*dz-k;
                int rgb = shade == 256 ? (sy>0 ? material.top().sample(fx,fz,size) : material.bottom().sample(fx,1-fz,size))
                        : shade == 180 ? (sx>0 ? material.east().sample(1-fz,1-fy,size) : material.west().sample(fz,1-fy,size))
                        : (sz>0 ? material.south().sample(fx,1-fy,size) : material.north().sample(1-fx,1-fy,size));
                if (rgb != 0) {
                    depth[pixel] = t;
                    for (int c=0; c<3; c++) rgba[4*pixel+c] = (byte)(((rgb >> (16-8*c)) & 255)*shade >> 8);
                    rgba[4*pixel+3] = (byte)(material.top().translucent()?Math.clamp(rgb>>>24,31,224):255);
                    return true;
                }
            }
            if (tx >= ty && tx >= tz) { t=tx; tx-=sx/dx; u-=sx; shade=180; }
            else if (ty >= tz) { t=ty; ty-=sy/dy; v-=sy; shade=256; }
            else { t=tz; tz-=sz/dz; k-=sz; shade=216; }
        }
        return false;
    }
}
