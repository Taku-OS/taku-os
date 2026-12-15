#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
#include "taku_film.h"
#include "taku_lut.h"
#include <math.h>
#include <string.h>

static int clampi(int v,int lo,int hi) {return v<lo?lo:v>hi?hi:v;}
static double clampd(double v) {return v<0?0:v>255?255:v;}
static uint32_t hash(uint32_t n) {n^=n>>16;n*=0x7feb352dU;n^=n>>15;n*=0x846ca68bU;return n^(n>>16);}
static uint32_t sample(const uint32_t *p,int u,int v,int W,int H,int origin,int us,int vs) {
    return p[origin+clampi(u,0,W-1)*us+clampi(v,0,H-1)*vs];
}
static double blended(double a,double b,int mode) {
    if(mode==0)return 255-(255-a)*(255-b)/255;
    if(mode==1)return a*b/255;
    if(mode==2)return a<=127.5?2*a*b/255:255-2*(255-a)*(255-b)/255;
    /* W3C soft-light, encoded-sRGB channels normalized to 0..1. */
    double x=a/255,y=b/255;
    double d=x<=.25?((16*x-12)*x+4)*x:sqrt(x);
    return 255*(y<=.5?x-(1-2*y)*x*(1-x):x+(2*y-1)*(d-x));
}
static int border_color(int u,int v,int W,int frame,int hole,int period,
    const int16_t *left,const int16_t *right,const int16_t *top,const int16_t *lower) {
    if(!frame)return -1;
    if(u>=left[v]&&u<right[v]&&v>=top[u]&&v<lower[u])return -1;
    if(frame==1) {
        if((u<hole||u>=W-hole)&&(v%period)<period/2)return 0xe7ddc8;
        return 0x15130f;
    }
    return frame==3?0xe9e2cf:0xf4efdf;
}
/* Original 3x5 bitmap glyphs; bit 14 is upper left. */
static const unsigned short digits[10]={31599,11415,29671,29647,23497,31183,31215,29257,31727,31695};
static void calendar(int64_t millis,int offset,int out[8]) {
    int64_t z=(millis+(int64_t)offset*60000)/86400000;
    if(millis+(int64_t)offset*60000<0&&(millis+(int64_t)offset*60000)%86400000)z--;
    z+=719468;int64_t era=(z>=0?z:z-146096)/146097;
    unsigned doe=(unsigned)(z-era*146097),yoe=(doe-doe/1460+doe/36524-doe/146096)/365;
    int year=(int)yoe+(int)era*400;unsigned doy=doe-(365*yoe+yoe/4-yoe/100),mp=(5*doy+2)/153;
    int day=(int)(doy-(153*mp+2)/5+1),month=(int)mp+(mp<10?3:-9);year+=month<=2;
    year%=100;out[0]=year/10;out[1]=year%10;out[2]=-1;out[3]=month/10;out[4]=month%10;
    out[5]=-1;out[6]=day/10;out[7]=day%10;
}
static int date_pixel(int u,int v,int W,int H,int short_edge,int frame,const int date[8]) {
    int scale=clampi(short_edge/240,1,4),margin=clampi(short_edge/30,2,64);
    int x=W-margin-31*scale,y=H-margin-5*scale;
    if(frame==2)y=H-clampi((int)(short_edge*.09),5*scale+1,H);
    if(x<0||y<0||u<x||v<y||u>=x+31*scale||v>=y+5*scale)return 0;
    int dx=(u-x)/scale,dy=(v-y)/scale,index=dx/4,col=dx%4;
    if(col==3||index>=8)return 0;
    if(date[index]<0)return dy==4&&col==1;
    return (digits[date[index]]>>(14-dy*3-col))&1;
}
static void taku_film_apply_range(const uint32_t *original,const uint32_t *graded,uint32_t *output,
    int width,int height,int rotation,double grain,int grain_size,double vignette,
    double chromatic,double soft_focus,double sharpen,const uint32_t *textures,
    const int *blends,const int *opacities,const int *seeds,int layers,int frame,
    int date,int utc_offset,int mix,uint32_t seed,int64_t wall_clock_ms,int y_begin,int y_end) {
    int count=width*height;
    if(!mix) {memcpy(output+(size_t)y_begin*width,original+(size_t)y_begin*width,(size_t)(y_end-y_begin)*width*sizeof(*output));return;}
    int W=rotation%180?height:width,H=rotation%180?width:height,short_edge=width<height?width:height;
    int radius=clampi((short_edge+120)/240,1,5),stamp[8]={0};
    const int neighbors_active=soft_focus>0||sharpen>0;
    if(date)calendar(wall_clock_ms,utc_offset,stamp);
    int texture_shift[4][2];
    for(int j=0;j<layers;j++) {uint32_t s=seeds[j]?hash(seed+(uint32_t)j*17):0;
        texture_shift[j][0]=(int)(s&127);texture_shift[j][1]=(int)((s>>8)&127);}
    /* Bounded axis tables, not frame-sized storage. The Java contract bounds
       both source axes to 1280; the same bound holds after upright rotation.
       Preserve the original division/multiply order when computing coordinates. */
    double nu[1280],nv[1280],opacity[4];
    int16_t du_axis[1280],dv_axis[1280],left[1280],right[1280],top[1280],lower[1280];
    uint16_t tu[1280],tv[1280],gu[1280],gv[1280];
    int side=clampi((int)floor(short_edge*(frame==2?.055:frame==1?.06:.035)+.5),1,short_edge);
    int bottom=frame==2?clampi((int)floor(short_edge*.18+.5),1,H):side;
    int hole=clampi(side/3,1,side),period=clampi(short_edge/10,3,short_edge+3);
    for(int u=0;u<W;u++) {
        nu[u]=2*(u+.5)/W-1;du_axis[u]=(int16_t)floor(nu[u]*chromatic*short_edge+.5);
        tu[u]=(uint16_t)(u*128/W);gu[u]=(uint16_t)(u/grain_size);
        top[u]=(int16_t)(side+(frame==3?(int)(hash((uint32_t)(u/3+37))%3)-1:0));
        lower[u]=(int16_t)(H-bottom-(frame==3?(int)(hash((uint32_t)(u/3+61))%3)-1:0));
    }
    for(int v=0;v<H;v++) {
        nv[v]=2*(v+.5)/H-1;dv_axis[v]=(int16_t)floor(nv[v]*chromatic*short_edge+.5);
        tv[v]=(uint16_t)(v*128/H);gv[v]=(uint16_t)(v/grain_size);
        left[v]=(int16_t)(side+(frame==3?(int)(hash((uint32_t)(v/3))%3)-1:0));
        right[v]=(int16_t)(W-side-(frame==3?(int)(hash((uint32_t)(v/3+19))%3)-1:0));
    }
    for(int j=0;j<layers;j++)opacity[j]=opacities[j]/65536.0;
    uint32_t grain_seed=hash(seed);
    int origin=0,us=1,vs=width,step_u=1,step_v=0;
    switch(rotation) {
        case 90:origin=(height-1)*width;us=-width;vs=1;step_u=0;step_v=1;break;
        case 180:origin=count-1;us=-1;vs=-width;step_u=-1;step_v=0;break;
        case 270:origin=width-1;us=width;vs=-1;step_u=0;step_v=-1;break;
        default:break;
    }
    const int neighbor_u=radius*us,neighbor_v=radius*vs;
    /* A grain cell has the same random factor for grain_size squared pixels.
       Cache only one logical row/column, reusing it across matching source
       rows. The factored prefix retains the original left-to-right double
       operations; the luma-dependent suffix is still evaluated per pixel. */
    double grain_row[1280];
    const int grain_cached=grain>0&&grain_size>1;
    int grain_row_key=-1;
    for(int y=y_begin;y<y_end;y++) {
        int u=0,v=y;
        switch(rotation) {case 90:u=height-y-1;v=0;break;case 180:u=width-1;v=height-y-1;break;case 270:u=y;v=width-1;break;default:break;}
        if(grain_cached) {
            int outer_cell=step_u?gv[v]:gu[u];
            if(outer_cell!=grain_row_key) {
                grain_row_key=outer_cell;
                int length=step_u?W:H;
                for(int j=0;j<length;) {
                    int cell=step_u?gu[j]:gv[j];
                    uint32_t coordinate=step_u?(uint32_t)cell*8192U+(uint32_t)outer_cell:
                        (uint32_t)outer_cell*8192U+(uint32_t)cell;
                    uint32_t random=hash(coordinate^grain_seed);
                    double factor=((double)(random&65535)/32767.5-1)*grain*255;
                    do {grain_row[j++]=factor;}while(j<length&&(step_u?gu[j]:gv[j])==cell);
                }
            }
        }
        for(int x=0;x<width;x++,u+=step_u,v+=step_v) {
            int i=y*width+x;
            double c[3];
            int border=border_color(u,v,W,frame,hole,period,left,right,top,lower);
            int stamp_pixel=date&&date_pixel(u,v,W,H,short_edge,frame,stamp);
            if(stamp_pixel) {c[0]=255;c[1]=157;c[2]=54;}
            else if(border>=0)for(int ch=0;ch<3;ch++)c[ch]=(border>>(16-ch*8))&255;
            else {
                double nx=nu[u],ny=nv[v];
                int du=du_axis[u],dv=dv_axis[v];
                int shared=du==0&&dv==0;
                /* When shifts are zero retain the shared packed-word path.
                   Otherwise prove all three centers and all four neighbors
                   are in bounds before replacing clamped affine addresses
                   with i + direction*delta +/- fixed neighbor strides. */
                int interior=0;
                if(!shared) {
                    int margin_u=(neighbors_active?radius:0)+(du<0?-du:du);
                    int margin_v=(neighbors_active?radius:0)+(dv<0?-dv:dv);
                    interior=u>=margin_u&&u<W-margin_u&&v>=margin_v&&v<H-margin_v;
                }
                double shading=1-vignette*fmin(1,(nx*nx+ny*ny)*.5);
                if(interior) {
                    int delta=du*us+dv*vs;
                    for(int channel=0;channel<3;channel++) {
                        int direction=channel==0?1:channel==2?-1:0,shift=16-channel*8;
                        int at=i+direction*delta;
                        double center=(graded[at]>>shift)&255,value=center;
                        if(neighbors_active) {
                            double neighbors=((graded[at-neighbor_u]>>shift)&255)
                                +((graded[at+neighbor_u]>>shift)&255)
                                +((graded[at-neighbor_v]>>shift)&255)
                                +((graded[at+neighbor_v]>>shift)&255);
                            value=center+soft_focus*(neighbors-4*center)/8+sharpen*(4*center-neighbors)/4;
                        }
                        c[channel]=clampd(value)*shading;
                    }
                } else {
                    uint32_t center_pixel=0,neighbor_pixels[4]={0};
                    if(shared) {
                        center_pixel=graded[i];
                        if(neighbors_active) {
                            neighbor_pixels[0]=sample(graded,u-radius,v,W,H,origin,us,vs);
                            neighbor_pixels[1]=sample(graded,u+radius,v,W,H,origin,us,vs);
                            neighbor_pixels[2]=sample(graded,u,v-radius,W,H,origin,us,vs);
                            neighbor_pixels[3]=sample(graded,u,v+radius,W,H,origin,us,vs);
                        }
                    }
                    for(int channel=0;channel<3;channel++) {
                        int direction=channel==0?1:channel==2?-1:0,shift=16-channel*8;
                        int su=u+direction*du,sv=v+direction*dv;
                        double center=((shared?center_pixel:sample(graded,su,sv,W,H,origin,us,vs))>>shift)&255,value=center;
                        if(neighbors_active) {
                            double neighbors=(((shared?neighbor_pixels[0]:sample(graded,su-radius,sv,W,H,origin,us,vs))>>shift)&255)
                                +(((shared?neighbor_pixels[1]:sample(graded,su+radius,sv,W,H,origin,us,vs))>>shift)&255)
                                +(((shared?neighbor_pixels[2]:sample(graded,su,sv-radius,W,H,origin,us,vs))>>shift)&255)
                                +(((shared?neighbor_pixels[3]:sample(graded,su,sv+radius,W,H,origin,us,vs))>>shift)&255);
                            value=center+soft_focus*(neighbors-4*center)/8+sharpen*(4*center-neighbors)/4;
                        }
                        c[channel]=clampd(value)*shading;
                    }
                }
                if(grain>0) {
                    double luma=(77*c[0]+150*c[1]+29*c[2])/256;
                    double factor;
                    if(grain_cached)factor=grain_row[step_u?u:v];
                    else {
                        uint32_t random=hash(((uint32_t)gu[u]*8192U+(uint32_t)gv[v])^grain_seed);
                        factor=((double)(random&65535)/32767.5-1)*grain*255;
                    }
                    double noise=factor*(4*luma*(255-luma)/(255*255));
                    for(int ch=0;ch<3;ch++)c[ch]=clampd(c[ch]+noise);
                }
                for(int layer=0;layer<layers;layer++) {
                    int tx=(tu[u]+texture_shift[layer][0])&127,ty=(tv[v]+texture_shift[layer][1])&127;
                    uint32_t tex=textures[layer*128*128+ty*128+tx];
                    /* Select the layer operator once, keeping each channel's
                       original double expression and layer order unchanged. */
                    if(blends[layer]==0) {
                        for(int ch=0;ch<3;ch++) {
                            double a=c[ch],b=(tex>>(16-ch*8))&255;
                            c[ch]+=(255-(255-a)*(255-b)/255-c[ch])*opacity[layer];
                        }
                    } else if(blends[layer]==1) {
                        for(int ch=0;ch<3;ch++) {
                            double a=c[ch],b=(tex>>(16-ch*8))&255;
                            c[ch]+=(a*b/255-c[ch])*opacity[layer];
                        }
                    } else for(int ch=0;ch<3;ch++)c[ch]+=(blended(c[ch],(tex>>(16-ch*8))&255,blends[layer])-c[ch])*opacity[layer];
                }
            }
            uint32_t result=original[i]&0xff000000U;
            if(mix==65536) {
                for(int ch=0;ch<3;ch++) {
                    /* The bounded value is nonnegative: truncation equals floor. */
                    int shift=16-ch*8,value=(int)(clampd(c[ch])+.5);
                    result|=(uint32_t)value<<shift;
                }
            } else for(int ch=0;ch<3;ch++) {int shift=16-ch*8,value=(int)(clampd(c[ch])+.5);
                result|=(uint32_t)((((original[i]>>shift)&255)*(65536-mix)+value*mix+32768)>>16)<<shift;}
            output[i]=result;
        }
    }
}

/* The dispatcher owns every borrowed address until all native workers finish.
   No worker is attached to a JVM or calls JNI. The gate is never waited on in
   apply: only prepare/shutdown may wait for another caller to finish its job. */
#ifdef TAKU_FILM_POOL_TEST
#include "taku_film_pool.h"
#endif
#include <errno.h>
#include <fenv.h>
#include <pthread.h>
#include <stdint.h>
#include <time.h>
#include <stdatomic.h>

enum { FILM_WORKERS=2, FILM_WORKER_STACK=256*1024, FILM_STACK_MAX=288*1024, FILM_PARALLEL_MIN=640*480 };
typedef struct {
    const uint32_t *original,*graded,*textures;
    uint32_t *output;
    int width,height,rotation,grain_size;
    double grain,vignette,chromatic,soft_focus,sharpen;
    const int *blends,*opacities,*seeds;
    int layers,frame,date,utc_offset,mix;
    uint32_t seed;
    int64_t wall_clock_ms;
} FilmJob;
typedef struct {
    taku_row_range_fn run;
    const void *context;
    size_t units;
    fenv_t environment;
    taku_pool_diagnostics *diagnostics;
    int64_t dispatched_ns;
} RowJob;
static pthread_mutex_t film_gate=PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t film_state=PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t film_work=PTHREAD_COND_INITIALIZER;
static pthread_cond_t film_done=PTHREAD_COND_INITIALIZER;
static pthread_t film_threads[FILM_WORKERS];
static int film_ids[FILM_WORKERS]={0,1};
static int film_ready,film_prepared,film_stop,film_pending,film_failed;
static uint64_t film_serial;
static RowJob film_job;
static _Atomic unsigned film_next_part;
static unsigned film_stack_bytes[FILM_WORKERS];
#ifdef TAKU_FILM_POOL_TEST
static int film_fail_create=-1,film_fail_environment=-1,film_hold,film_held,film_test_fixed_three;
static _Atomic unsigned film_dispatches,film_fallbacks,film_live,film_diagnostic_clocks,film_wait_cycles;
#endif

static int64_t film_diagnostic_now(clockid_t clock) {
#ifdef TAKU_FILM_POOL_TEST
    atomic_fetch_add(&film_diagnostic_clocks,1);
#endif
    struct timespec value;
    if(clock_gettime(clock,&value)!=0)return -1;
    return (int64_t)value.tv_sec*1000000000LL+value.tv_nsec;
}
static int64_t film_diagnostic_delta(int64_t end,int64_t start) {
    return start>=0&&end>=start?end-start:-1;
}
static void film_rows(const void *context,size_t begin,size_t end) {
    const FilmJob *j=(const FilmJob*)context;
    taku_film_apply_range(j->original,j->graded,j->output,j->width,j->height,j->rotation,
        j->grain,j->grain_size,j->vignette,j->chromatic,j->soft_focus,j->sharpen,j->textures,
        j->blends,j->opacities,j->seeds,j->layers,j->frame,j->date,j->utc_offset,j->mix,
        j->seed,j->wall_clock_ms,(int)begin,(int)end);
}
static __attribute__((noinline)) void film_prefault_stack(void) {
    volatile unsigned char pages[64*1024];
    /* Keep the region contiguous: volatile stores alone may be split into
       unrelated tiny slots by scalar replacement during optimization. */
    __asm__ volatile("" : : "r"(pages) : "memory");
    for(size_t i=0;i<sizeof(pages);i+=4096)pages[i]=0;
    pages[sizeof(pages)-1]=0;
}
/* floor(part*units/parts), without multiplying the full size_t range. */
static size_t row_boundary(size_t units,unsigned part,unsigned parts) {
    return (units/parts)*part+(units%parts)*part/parts;
}
static void film_run_parts(const RowJob *job,unsigned who) {
#ifdef TAKU_FILM_POOL_TEST
    /* Test-only same-pool AB reference; the old three assignments are exact.
       The gate prevents changing this flag while any job borrows its context. */
    if(film_test_fixed_three) {
        job->run(job->context,row_boundary(job->units,who,3),row_boundary(job->units,who+1,3));
        return;
    }
#else
    (void)who;
#endif
    const unsigned parts=job->units<24?(unsigned)job->units:24;
    for(;;) {
        const unsigned part=atomic_fetch_add_explicit(&film_next_part,1,memory_order_relaxed);
        if(part>=parts)return;
        /* Unique part claims write disjoint ranges. This loop performs useful
           work, never polls for another thread and never duplicates a range. */
        job->run(job->context,row_boundary(job->units,part,parts),row_boundary(job->units,part+1,parts));
    }
}
static void *film_worker(void *argument) {
    int id=*(const int*)argument;
    pthread_mutex_lock(&film_state);
#ifdef TAKU_FILM_POOL_TEST
    atomic_fetch_add(&film_live,1);
#endif
#if defined(__APPLE__)
    film_stack_bytes[id]=(unsigned)pthread_get_stacksize_np(pthread_self());
#elif defined(__linux__)
    pthread_attr_t actual;
    if(pthread_getattr_np(pthread_self(),&actual)==0) {
        size_t bytes=0;pthread_attr_getstacksize(&actual,&bytes);
        film_stack_bytes[id]=(unsigned)bytes;pthread_attr_destroy(&actual);
    }
#endif
    if(film_stack_bytes[id]>=128*1024&&film_stack_bytes[id]<=FILM_STACK_MAX)film_prefault_stack();
    film_ready++;
    uint64_t seen=film_serial;
    pthread_cond_broadcast(&film_done);
    for(;;) {
        while(!film_stop&&seen==film_serial)pthread_cond_wait(&film_work,&film_state);
        if(film_stop)break;
        RowJob job=film_job;seen=film_serial;
#ifdef TAKU_FILM_POOL_TEST
        film_held++;pthread_cond_broadcast(&film_done);
        while(film_hold)pthread_cond_wait(&film_work,&film_state);
        film_held--;
#endif
        pthread_mutex_unlock(&film_state);
        int64_t work_wall=0,work_cpu=0;
        if(job.diagnostics) {
            work_wall=film_diagnostic_now(CLOCK_MONOTONIC);
            work_cpu=film_diagnostic_now(CLOCK_THREAD_CPUTIME_ID);
            job.diagnostics->values[id?TAKU_POOL_WORKER1_DELAY:TAKU_POOL_WORKER0_DELAY]=
                film_diagnostic_delta(work_wall,job.dispatched_ns);
        }
        int failed=fesetenv(&job.environment)!=0;
#ifdef TAKU_FILM_POOL_TEST
        if(id==film_fail_environment)failed=1;
#endif
        if(!failed)film_run_parts(&job,(unsigned)id);
        if(job.diagnostics) {
            job.diagnostics->values[id?TAKU_POOL_WORKER1_CPU:TAKU_POOL_WORKER0_CPU]=
                film_diagnostic_delta(film_diagnostic_now(CLOCK_THREAD_CPUTIME_ID),work_cpu);
            job.diagnostics->values[id?TAKU_POOL_WORKER1_WALL:TAKU_POOL_WORKER0_WALL]=
                film_diagnostic_delta(film_diagnostic_now(CLOCK_MONOTONIC),work_wall);
        }
        pthread_mutex_lock(&film_state);
        if(failed)film_failed=1;
        film_pending--;pthread_cond_broadcast(&film_done);
    }
    film_ready--;
#ifdef TAKU_FILM_POOL_TEST
    atomic_fetch_sub(&film_live,1);
#endif
    pthread_cond_broadcast(&film_done);
    pthread_mutex_unlock(&film_state);
    return NULL;
}
static void film_stop_workers(int count) {
    pthread_mutex_lock(&film_state);
    film_stop=1;pthread_cond_broadcast(&film_work);
    pthread_mutex_unlock(&film_state);
    for(int i=0;i<count;i++)pthread_join(film_threads[i],NULL);
    pthread_mutex_lock(&film_state);
    film_ready=film_pending=film_failed=film_stop=film_prepared=0;
    film_serial=0;memset(&film_job,0,sizeof(film_job));
    memset(film_stack_bytes,0,sizeof(film_stack_bytes));
    pthread_mutex_unlock(&film_state);
}
int taku_film_pool_prepare(void) {
    if(pthread_mutex_trylock(&film_gate)!=0)return 0;
    if(film_prepared){pthread_mutex_unlock(&film_gate);return 1;}
    pthread_attr_t attributes;
    if(pthread_attr_init(&attributes)!=0){pthread_mutex_unlock(&film_gate);return 0;}
    if(pthread_attr_setstacksize(&attributes,FILM_WORKER_STACK)!=0) {
        pthread_attr_destroy(&attributes);pthread_mutex_unlock(&film_gate);return 0;
    }
    int created=0;
    for(;created<FILM_WORKERS;created++) {
        int result;
#ifdef TAKU_FILM_POOL_TEST
        if(created==film_fail_create)result=EAGAIN;
        else
#endif
        result=pthread_create(&film_threads[created],&attributes,film_worker,&film_ids[created]);
        if(result!=0)break;
    }
    pthread_attr_destroy(&attributes);
    if(created!=FILM_WORKERS) {
        film_stop_workers(created);pthread_mutex_unlock(&film_gate);return 0;
    }
    pthread_mutex_lock(&film_state);
    while(film_ready!=FILM_WORKERS)pthread_cond_wait(&film_done,&film_state);
    int bounded=1;
    for(int i=0;i<FILM_WORKERS;i++)if(film_stack_bytes[i]<128*1024||film_stack_bytes[i]>FILM_STACK_MAX)bounded=0;
    if(!bounded) {
        pthread_mutex_unlock(&film_state);film_stop_workers(FILM_WORKERS);
        pthread_mutex_unlock(&film_gate);return 0;
    }
    film_prepared=1;
    pthread_mutex_unlock(&film_state);
    pthread_mutex_unlock(&film_gate);
    return 1;
}
void taku_film_pool_shutdown(void) {
    pthread_mutex_lock(&film_gate);
    if(film_prepared)film_stop_workers(FILM_WORKERS);
    pthread_mutex_unlock(&film_gate);
}

/* The same two workers execute Film rows or LUT pixels synchronously.
 * No borrowed context or address escapes this call or survives worker completion. */
int taku_row_pool_try_run_diagnostic(taku_row_range_fn run,const void *context,size_t units,
                                    taku_pool_diagnostics *diagnostics) {
    if(diagnostics)memset(diagnostics,0,sizeof(*diagnostics));
    if(run==NULL||units<3) {
        if(diagnostics)diagnostics->values[TAKU_POOL_REASON]=TAKU_POOL_INVALID;
#ifdef TAKU_FILM_POOL_TEST
        atomic_fetch_add(&film_fallbacks,1);
#endif
        return 0;
    }
    if(pthread_mutex_trylock(&film_gate)!=0) {
        if(diagnostics)diagnostics->values[TAKU_POOL_REASON]=TAKU_POOL_BUSY;
#ifdef TAKU_FILM_POOL_TEST
        atomic_fetch_add(&film_fallbacks,1);
#endif
        return 0;
    }
    RowJob job={.run=run,.context=context,.units=units,.diagnostics=diagnostics};
    if(!film_prepared||fegetenv(&job.environment)!=0) {
        if(diagnostics)diagnostics->values[TAKU_POOL_REASON]=film_prepared?TAKU_POOL_ENV_CAPTURE:TAKU_POOL_UNPREPARED;
        pthread_mutex_unlock(&film_gate);
#ifdef TAKU_FILM_POOL_TEST
        atomic_fetch_add(&film_fallbacks,1);
#endif
        return 0;
    }
    int64_t lock_wall=0,lock_cpu=0;
    if(diagnostics) {lock_wall=film_diagnostic_now(CLOCK_MONOTONIC);lock_cpu=film_diagnostic_now(CLOCK_THREAD_CPUTIME_ID);}
    pthread_mutex_lock(&film_state);
    if(diagnostics) {
        diagnostics->values[TAKU_POOL_PUBLISH_LOCK_CPU]=film_diagnostic_delta(film_diagnostic_now(CLOCK_THREAD_CPUTIME_ID),lock_cpu);
        diagnostics->values[TAKU_POOL_PUBLISH_LOCK_WALL]=film_diagnostic_delta(film_diagnostic_now(CLOCK_MONOTONIC),lock_wall);
        diagnostics->values[TAKU_POOL_MODE]=1;
        diagnostics->values[TAKU_POOL_WORKER_COUNT]=FILM_WORKERS;
        job.dispatched_ns=film_diagnostic_now(CLOCK_MONOTONIC);
    }
    atomic_store_explicit(&film_next_part,0,memory_order_relaxed);
    film_job=job;film_pending=FILM_WORKERS;film_failed=0;film_serial++;
#ifdef TAKU_FILM_POOL_TEST
    atomic_fetch_add(&film_dispatches,1);
#endif
    pthread_cond_broadcast(&film_work);
    pthread_mutex_unlock(&film_state);
    int64_t work_wall=0,work_cpu=0;
    if(diagnostics) {
        diagnostics->values[TAKU_POOL_DISPATCH_WALL]=film_diagnostic_delta(film_diagnostic_now(CLOCK_MONOTONIC),job.dispatched_ns);
        work_wall=film_diagnostic_now(CLOCK_MONOTONIC);work_cpu=film_diagnostic_now(CLOCK_THREAD_CPUTIME_ID);
    }
    film_run_parts(&job,2);
    if(diagnostics) {
        diagnostics->values[TAKU_POOL_CALLER_CPU]=film_diagnostic_delta(film_diagnostic_now(CLOCK_THREAD_CPUTIME_ID),work_cpu);
        diagnostics->values[TAKU_POOL_CALLER_WALL]=film_diagnostic_delta(film_diagnostic_now(CLOCK_MONOTONIC),work_wall);
        lock_wall=film_diagnostic_now(CLOCK_MONOTONIC);lock_cpu=film_diagnostic_now(CLOCK_THREAD_CPUTIME_ID);
    }
    pthread_mutex_lock(&film_state);
    if(diagnostics) {
        diagnostics->values[TAKU_POOL_RECLAIM_LOCK_CPU]=film_diagnostic_delta(film_diagnostic_now(CLOCK_THREAD_CPUTIME_ID),lock_cpu);
        diagnostics->values[TAKU_POOL_RECLAIM_LOCK_WALL]=film_diagnostic_delta(film_diagnostic_now(CLOCK_MONOTONIC),lock_wall);
    }
    while(film_pending) {
        int64_t wait_wall=0,wait_cpu=0;
        if(diagnostics) {wait_wall=film_diagnostic_now(CLOCK_MONOTONIC);wait_cpu=film_diagnostic_now(CLOCK_THREAD_CPUTIME_ID);}
        /* pthread_cond_wait returns only after re-acquiring film_state.
         * These intervals include both condition sleep and that re-acquisition;
         * they do not pretend to separate those opaque pthread internals. */
#ifdef TAKU_FILM_POOL_TEST
        atomic_fetch_add(&film_wait_cycles,1);
#endif
        pthread_cond_wait(&film_done,&film_state);
        if(diagnostics) {
            diagnostics->values[TAKU_POOL_CONDITION_CPU]+=film_diagnostic_delta(film_diagnostic_now(CLOCK_THREAD_CPUTIME_ID),wait_cpu);
            diagnostics->values[TAKU_POOL_CONDITION_WALL]+=film_diagnostic_delta(film_diagnostic_now(CLOCK_MONOTONIC),wait_wall);
        }
    }
    if(diagnostics) {
        diagnostics->values[TAKU_POOL_JOIN_CPU]=film_diagnostic_delta(film_diagnostic_now(CLOCK_THREAD_CPUTIME_ID),lock_cpu);
        diagnostics->values[TAKU_POOL_JOIN_WALL]=film_diagnostic_delta(film_diagnostic_now(CLOCK_MONOTONIC),lock_wall);
    }
    int failed=film_failed;
    memset(&film_job,0,sizeof(film_job));
    pthread_mutex_unlock(&film_state);
    /* Every worker is finished before a failure rerenders the complete output
     * and before this call returns to JNI's critical-array release. */
    if(failed) {
        if(diagnostics) {
            diagnostics->values[TAKU_POOL_MODE]=2;diagnostics->values[TAKU_POOL_REASON]=TAKU_POOL_ENV_APPLY;
            work_wall=film_diagnostic_now(CLOCK_MONOTONIC);work_cpu=film_diagnostic_now(CLOCK_THREAD_CPUTIME_ID);
        }
        job.run(job.context,0,units);
        if(diagnostics) {
            diagnostics->values[TAKU_POOL_RERENDER_CPU]=film_diagnostic_delta(film_diagnostic_now(CLOCK_THREAD_CPUTIME_ID),work_cpu);
            diagnostics->values[TAKU_POOL_RERENDER_WALL]=film_diagnostic_delta(film_diagnostic_now(CLOCK_MONOTONIC),work_wall);
        }
    }
    pthread_mutex_unlock(&film_gate);
    return 1;
}
int taku_row_pool_try_run(taku_row_range_fn run,const void *context,size_t units) {
    return taku_row_pool_try_run_diagnostic(run,context,units,NULL);
}

static void film_apply(const uint32_t *original,const uint32_t *graded,uint32_t *output,
    int width,int height,int rotation,double grain,int grain_size,double vignette,
    double chromatic,double soft_focus,double sharpen,const uint32_t *textures,
    const int *blends,const int *opacities,const int *seeds,int layers,int frame,
    int date,int utc_offset,int mix,uint32_t seed,int64_t wall_clock_ms,taku_pool_diagnostics *diagnostics) {
    int64_t total_wall=0,total_cpu=0;
    if(diagnostics) {
        memset(diagnostics,0,sizeof(*diagnostics));
        total_wall=film_diagnostic_now(CLOCK_MONOTONIC);total_cpu=film_diagnostic_now(CLOCK_THREAD_CPUTIME_ID);
    }
    FilmJob job={.original=original,.graded=graded,.textures=textures,.output=output,
        .width=width,.height=height,.rotation=rotation,.grain_size=grain_size,.grain=grain,
        .vignette=vignette,.chromatic=chromatic,.soft_focus=soft_focus,.sharpen=sharpen,
        .blends=blends,.opacities=opacities,.seeds=seeds,.layers=layers,.frame=frame,.date=date,
        .utc_offset=utc_offset,.mix=mix,.seed=seed,.wall_clock_ms=wall_clock_ms};
    int reason=width*(int64_t)height<=FILM_PARALLEL_MIN?TAKU_POOL_SMALL:
        !mix?TAKU_POOL_ZERO_MIX:(output==original||output==graded)?TAKU_POOL_ALIAS:TAKU_POOL_INVALID;
    if(output!=original&&output!=graded&&mix&&height>=3&&width*(int64_t)height>FILM_PARALLEL_MIN) {
        int completed=diagnostics?
            taku_row_pool_try_run_diagnostic(film_rows,&job,(size_t)height,diagnostics):
            taku_row_pool_try_run(film_rows,&job,(size_t)height);
        if(completed)goto done;
        reason=diagnostics?(int)diagnostics->values[TAKU_POOL_REASON]:TAKU_POOL_UNPREPARED;
    } else {
#ifdef TAKU_FILM_POOL_TEST
        atomic_fetch_add(&film_fallbacks,1);
#endif
    }
    int64_t work_wall=0,work_cpu=0;
    if(diagnostics) {
        diagnostics->values[TAKU_POOL_REASON]=reason;
        work_wall=film_diagnostic_now(CLOCK_MONOTONIC);work_cpu=film_diagnostic_now(CLOCK_THREAD_CPUTIME_ID);
    }
    film_rows(&job,0,(size_t)height);
    if(diagnostics) {
        diagnostics->values[TAKU_POOL_CALLER_CPU]=film_diagnostic_delta(film_diagnostic_now(CLOCK_THREAD_CPUTIME_ID),work_cpu);
        diagnostics->values[TAKU_POOL_CALLER_WALL]=film_diagnostic_delta(film_diagnostic_now(CLOCK_MONOTONIC),work_wall);
    }
done:
    if(diagnostics) {
        diagnostics->values[TAKU_POOL_TOTAL_CPU]=film_diagnostic_delta(film_diagnostic_now(CLOCK_THREAD_CPUTIME_ID),total_cpu);
        diagnostics->values[TAKU_POOL_TOTAL_WALL]=film_diagnostic_delta(film_diagnostic_now(CLOCK_MONOTONIC),total_wall);
    }
}
void taku_film_apply(const uint32_t *original,const uint32_t *graded,uint32_t *output,
    int width,int height,int rotation,double grain,int grain_size,double vignette,
    double chromatic,double soft_focus,double sharpen,const uint32_t *textures,
    const int *blends,const int *opacities,const int *seeds,int layers,int frame,
    int date,int utc_offset,int mix,uint32_t seed,int64_t wall_clock_ms) {
    film_apply(original,graded,output,width,height,rotation,grain,grain_size,vignette,
        chromatic,soft_focus,sharpen,textures,blends,opacities,seeds,layers,frame,
        date,utc_offset,mix,seed,wall_clock_ms,NULL);
}
void taku_film_apply_diagnostic(const uint32_t *original,const uint32_t *graded,uint32_t *output,
    int width,int height,int rotation,double grain,int grain_size,double vignette,
    double chromatic,double soft_focus,double sharpen,const uint32_t *textures,
    const int *blends,const int *opacities,const int *seeds,int layers,int frame,
    int date,int utc_offset,int mix,uint32_t seed,int64_t wall_clock_ms,
    taku_pool_diagnostics *diagnostics) {
    film_apply(original,graded,output,width,height,rotation,grain,grain_size,vignette,
        chromatic,soft_focus,sharpen,textures,blends,opacities,seeds,layers,frame,
        date,utc_offset,mix,seed,wall_clock_ms,diagnostics);
}

#ifdef TAKU_FILM_POOL_TEST
int taku_film_pool_test_fixed_three(int enabled) {
    if(pthread_mutex_trylock(&film_gate)!=0)return 0;
    film_test_fixed_three=enabled!=0;pthread_mutex_unlock(&film_gate);return 1;
}
int taku_film_pool_test_fail_create(int index) {
    if(index< -1||index>=FILM_WORKERS||pthread_mutex_trylock(&film_gate)!=0)return 0;
    film_fail_create=index;pthread_mutex_unlock(&film_gate);return 1;
}
int taku_film_pool_test_fail_environment(int index) {
    if(index< -1||index>=FILM_WORKERS||pthread_mutex_trylock(&film_gate)!=0)return 0;
    film_fail_environment=index;pthread_mutex_unlock(&film_gate);return 1;
}
void taku_film_pool_test_hold_workers(int hold) {
    pthread_mutex_lock(&film_state);film_hold=hold!=0;
    pthread_cond_broadcast(&film_work);pthread_mutex_unlock(&film_state);
}
int taku_film_pool_test_wait_held(int count,int timeout_ms) {
    struct timespec until;clock_gettime(CLOCK_REALTIME,&until);
    until.tv_sec+=timeout_ms/1000;until.tv_nsec+=(long)(timeout_ms%1000)*1000000;
    if(until.tv_nsec>=1000000000L){until.tv_sec++;until.tv_nsec-=1000000000L;}
    pthread_mutex_lock(&film_state);
    int result=0;
    while(film_held<count) {
        if(pthread_cond_timedwait(&film_done,&film_state,&until)!=0)goto done;
    }
    result=1;
done:pthread_mutex_unlock(&film_state);return result;
}
unsigned taku_film_pool_test_stat(int which) {
    if(which==0)return atomic_load(&film_dispatches);
    if(which==1)return atomic_load(&film_fallbacks);
    if(which==2)return atomic_load(&film_live);
    if(which==5)return atomic_load(&film_diagnostic_clocks);
    if(which==6)return atomic_load(&film_wait_cycles);
    if(which==3||which==4) {
        pthread_mutex_lock(&film_state);unsigned value=film_stack_bytes[which-3];
        pthread_mutex_unlock(&film_state);return value;
    }
    return 0;
}
#endif
