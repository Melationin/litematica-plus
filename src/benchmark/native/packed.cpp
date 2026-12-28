// Single-thread reference implementation of JavaPreview.draw. No TuffViewer model processing.
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>

namespace {
struct Face {
    const uint32_t* pixels;
    const Face* under;
    int tint;
    uint32_t sample(double u, double v, int size) const {
        int i=std::clamp(int(u*size),0,size-1), j=std::clamp(int(v*size),0,size-1);
        uint32_t p=pixels[(1024-4*size*size)/3+j*size+i];
        if ((p>>24)<32) return under ? under->sample(u,v,size) : 0;
        if (tint==-1) return p;
        uint32_t rgb=0xff000000;
        for (int c=0;c<24;c+=8) rgb|=(((p>>c)&255)*((tint>>c)&255)/255)<<c;
        return rgb;
    }
};

struct Region {
    int x,y,z,w,h,d,bits,count;
    const uint64_t* const* pages;
    const Face* const* faces;
    uint64_t word(size_t i) const {
        auto page=pages[i>>8];
        return page ? page[i&255] : 0;
    }
    auto at(int u,int v,int k) const {
        size_t bit=((size_t(v)*d+k)*w+u)*bits;
        int shift=bit&63;
        uint64_t id=word(bit>>6)>>shift;
        if (shift+bits>64) id|=word((bit>>6)+1)<<(64-shift);
        id&=(1ull<<bits)-1;
        return id<size_t(count) ? faces+3*id : nullptr;
    }
};
static_assert(sizeof(Region)==48);
}

extern "C" __declspec(dllexport) void packed(const Region* regions,int count,const double* view,uint8_t* rgba) {
    const double S=view[0],C=view[1],H=view[2],T=.5,X=S*H,Y=T,Z=C*H;
    const double cx=view[3],cy=view[4],scale=view[5];
    int side=int(view[6]), mip=int(view[7]);
    std::vector<double> depth(side*side,-INFINITY);
    std::fill_n(rgba,side*side*4,0);
    for(int i=0;i<count;i++){
        const auto& r=regions[i];
        double xmax=double(r.x)+r.w, ymax=double(r.y)+r.h, zmax=double(r.z)+r.d;
        int x0=std::max(0,int((C*r.x-S*zmax-cx)/scale+side/2));
        int x1=std::min(side,1+int((C*xmax-S*r.z-cx)/scale+side/2));
        int y0=std::max(0,int((T*(S*r.x+C*r.z)-H*ymax-cy)/scale+side/2));
        int y1=std::min(side,1+int((T*(S*xmax+C*zmax)-H*r.y-cy)/scale+side/2));
        for(int py=y0;py<y1;py++) for(int px=x0;px<x1;px++){
            double a=cx+(px+.5-side/2)*scale,b=cy+(py+.5-side/2)*scale;
            double x=a*C+b*T*S-r.x,y=-b*H-r.y,z=-a*S+b*T*C-r.z;
            int pixel=py*side+px;
            double tx=(r.w-x)/X,ty=(r.h-y)/Y,tz=(r.d-z)/Z;
            double t=std::min({tx,ty,tz});
            if(t<=depth[pixel] || t<=std::max({-x/X,-y/Y,-z/Z})) continue;
            int u=std::clamp(int(x+t*X),0,r.w-1),v=std::clamp(int(y+t*Y),0,r.h-1),k=std::clamp(int(z+t*Z),0,r.d-1);
            int shade=t==ty?256:t==tx?180:216;
            tx=(u-x)/X; ty=(v-y)/Y; tz=(k-z)/Z;
            while(u>=0 && v>=0 && k>=0 && t>depth[pixel]){
                auto m=r.at(u,v,k);
                if(m && m[0]){
                    double fx=x+t*X-u,fy=y+t*Y-v,fz=z+t*Z-k;
                    auto rgb=shade==256?m[0]->sample(fx,fz,mip):shade==180?m[1]->sample(1-fz,1-fy,mip):m[2]->sample(fx,1-fy,mip);
                    if(rgb){
                        depth[pixel]=t;
                        for(int c=0;c<3;c++) rgba[4*pixel+c]=(((rgb>>(16-8*c))&255)*shade)>>8;
                        rgba[4*pixel+3]=255;
                        break;
                    }
                }
                if(tx>=ty && tx>=tz){ t=tx; tx-=1/X; --u; shade=180; }
                else if(ty>=tz){ t=ty; ty-=1/Y; --v; shade=256; }
                else { t=tz; tz-=1/Z; --k; shade=216; }
            }
        }
    }
}
