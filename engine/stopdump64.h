/* Read-only, bounded SE64 diagnostics. Caller holds the process execution turn
 * and supplies quiescent CPU/stack views. Never run handlers or scan for guessed
 * return addresses. No SeCpu ABI change; all history lives in driver TLS. */
#ifndef SE64_STOPDUMP64_H
#define SE64_STOPDUMP64_H
#include "seh64.h"
#include "abi.h"
#include <stdio.h>
#include <stdlib.h>
#include <inttypes.h>
#include <errno.h>
#include <fcntl.h>
#include <unistd.h>
#include <dirent.h>
#include <sys/stat.h>
#define SE_SD_RING64 64u
#define SE_SD_FRAMES64 64u
#define SE_SD_ARGS64 16u
#define SE_SD_NAME64 96u

typedef struct {uint64_t target,pc,rsp,steps;}SeStopEvent64;
typedef struct {uint64_t next;SeStopEvent64 events[SE_SD_RING64];}SeStopRing64;
static inline void se_stop_ring_record64(SeStopRing64*r,const SeCpu*c,uint64_t target){
 r->events[r->next++&(SE_SD_RING64-1)]=(SeStopEvent64){target,c->rip,c->r[4],c->steps};
}
typedef struct {uint64_t target,pc,rsp,args[SE_SD_ARGS64];uint8_t xmm[4][16];uint32_t valid;unsigned count;}SeStopCall64;
/* A clone detaches both shadow observer paths: TLS observers are owner-matched.
 * Shared mapping/stack lifetime must remain pinned by the embedding turn. */
static inline SeCpu se_stop_peek64(const SeCpu*c){SeCpu p=*c;p.error=0;p.platform_context=NULL;return p;}
static inline void se_stop_call64(SeStopCall64*out,const SeCpu*c,uint64_t target,unsigned n){
 memset(out,0,sizeof(*out));out->target=target;out->pc=c->rip;out->rsp=c->r[4];out->count=n>SE_SD_ARGS64?SE_SD_ARGS64:n;
 memcpy(out->xmm,c->xmm,sizeof out->xmm);
 static const unsigned regs[]={1,2,8,9};
 for(unsigned i=0;i<out->count&&i<4;i++){out->args[i]=c->r[regs[i]];out->valid|=1u<<i;}
 if(out->count>4){SeCpu p=se_stop_peek64(c);for(unsigned i=4;i<out->count;i++){
   if(out->rsp>UINT64_MAX-(0x28+8u*(i-4)))break;
   p.error=0;out->args[i]=se_load(&p,out->rsp+0x28+8u*(i-4),8);
   if(!p.error)out->valid|=1u<<i;
 }}
}
typedef struct {uint64_t address;const char*name;/* exact address, never guessed */}SeStopSymbol64;
typedef struct {const char*name,*type;}SeStopArg64;
typedef struct {const char*name;unsigned count;const SeStopArg64*args;}SeStopSignature64;
typedef struct {const SeCpu*cpu;uint64_t tid;const char*name,*state;int can_unwind;int synthetic_top;}SeStopThread64;
typedef struct {
 const SeUnwindModule64*modules;size_t module_count;
 const SeStopSymbol64*symbols;size_t symbol_count;
 const SeStopThread64*threads;size_t thread_count;
 const SeCpu*stop_cpu;const SeStopRing64*ring;const SeStopCall64*call;
 const SeStopSignature64*signature;
 uint64_t tid,read_calls,read_bytes,trace_records;
 int status;const char*reason,*consistency;
}SeStopReport64;

static inline void se_stop_json64(FILE*f,const char*s){
 fputc('"',f);if(s)for(const unsigned char*p=(const unsigned char*)s;*p;p++){
  if(*p=='"'||*p=='\\'){fputc('\\',f);fputc(*p,f);}
  else if(*p<32||*p>=127)fprintf(f,"\\u%04x",*p);else fputc(*p,f);
 }fputc('"',f);
}
static inline const char*se_stop_symbol64(const SeStopReport64*r,uint64_t pc){
 size_t lo=0,hi=r->symbol_count;while(lo<hi){size_t m=lo+(hi-lo)/2;
  if(r->symbols[m].address<pc)lo=m+1;else hi=m;
 }return lo<r->symbol_count&&r->symbols[lo].address==pc?r->symbols[lo].name:NULL;
}
static inline const SeUnwindImage64*se_stop_image64(const SeStopReport64*r,uint64_t pc){
 const SeUnwindImage64*found=NULL;
 if(r->module_count>128||(!r->modules&&r->module_count))return NULL;
 for(size_t i=0;i<r->module_count;i++){const SeUnwindModule64*m=&r->modules[i];
  if(m->size&&m->size<=UINT64_MAX-m->image.image_base&&pc>=m->image.image_base&&pc-m->image.image_base<m->size){if(found)return NULL;found=&m->image;}
 }return found;
}
static inline void se_stop_registers64(FILE*f,const SeCpu*c,uint64_t tid){
 static const char*names[]={"rax","rcx","rdx","rbx","rsp","rbp","rsi","rdi","r8","r9","r10","r11","r12","r13","r14","r15"};
 fprintf(f,"{\"record\":\"registers\",\"tid\":\"%"PRIu64"\",\"rip\":\"0x%"PRIx64"\",\"rflags\":\"0x%"PRIx64"\",\"defined_flags\":\"0x%"PRIx64"\",\"mxcsr\":\"0x%x\",\"gs_base\":\"0x%"PRIx64"\",\"last_error\":%u,\"steps\":\"%"PRIu64"\",\"cpu_error\":%d,\"gpr\":{",tid,c->rip,c->flags,c->defined_flags,c->mxcsr,c->gs_base,c->last_error,c->steps,c->error);
 for(unsigned i=0;i<16;i++)fprintf(f,"%s\"%s\":\"0x%016"PRIx64"\"",i?",":"",names[i],c->r[i]);
 fputs("},\"xmm_memory_order\":[",f);for(unsigned i=0;i<16;i++){fputs(i?",\"":"\"",f);for(unsigned k=0;k<16;k++)fprintf(f,"%02x",c->xmm[i][k]);fputc('"',f);}fputs("]}\n",f);
}
/* Return value is the number of real frames emitted. End/truncation gets an
 * explicit reason; failed lookups never fall back to a speculative stack scan. */
static inline unsigned se_stop_stack64(FILE*f,const SeStopReport64*r,const SeStopThread64*t){
 if(!t->cpu||!t->can_unwind){fprintf(f,"{\"record\":\"stack_end\",\"tid\":\"%"PRIu64"\",\"reason\":\"unavailable_not_quiescent_or_unstarted\",\"frames\":0}\n",t->tid);return 0;}
 SeCpu p=se_stop_peek64(t->cpu);SeContext64 x={.rip=p.rip,.rsp=p.r[4],.mxcsr=p.mxcsr,.eflags=(uint32_t)p.flags};
 memcpy(x.r,p.r,sizeof x.r);memcpy(x.xmm,p.xmm,sizeof x.xmm);
 if(t->synthetic_top&&r->call){x.rip=r->call->target;x.rsp=r->call->rsp;x.r[4]=x.rsp;}
 const char*end="frame_limit";unsigned n=0;int code=0;
 for(;n<SE_SD_FRAMES64&&x.rip;n++){
  uint64_t lookup=x.rip;/* Returned PCs refer to the preceding call instruction. */
  if(n&&lookup)lookup--;
  const SeUnwindImage64*im=se_stop_image64(r,lookup);SeRuntimeFunction64 rf={0};uint64_t base=0;
  p.error=0;int rc=im?se_rtl_lookup_function_entry64(&p,im,lookup,&rf,&base):SE_UNWIND_NOT_FOUND;
  int synthetic=n==0&&t->synthetic_top;
  const char*kind=synthetic?"synthetic_import":rc==SE_UNWIND_OK?"pdata":im&&rc==SE_UNWIND_NOT_FOUND?"leaf":"unknown";
  const char*symbol=se_stop_symbol64(r,rc==SE_UNWIND_OK?base+rf.begin:x.rip);
  fprintf(f,"{\"record\":\"frame\",\"tid\":\"%"PRIu64"\",\"index\":%u,\"pc\":\"0x%"PRIx64"\",\"rsp\":\"0x%"PRIx64"\",\"kind\":",t->tid,n,x.rip,x.rsp);se_stop_json64(f,kind);
  fprintf(f,",\"function\":\"0x%"PRIx64"\",\"offset\":\"0x%"PRIx64"\",\"symbol\":",rc==SE_UNWIND_OK?base+rf.begin:0,rc==SE_UNWIND_OK?x.rip-base-rf.begin:0);if(symbol)se_stop_json64(f,symbol);else fputs("null",f);fputs("}\n",f);
  SeContext64 next=x;
  if(synthetic||(im&&rc==SE_UNWIND_NOT_FOUND)){
   if(x.rsp>UINT64_MAX-8){end="stack_overflow";n++;break;}
   next.rip=se_load(&p,x.rsp,8);next.rsp=x.rsp+8;next.r[4]=next.rsp;code=p.error;
  }else if(rc==SE_UNWIND_OK){uint64_t est=0,hd=0,handler=0;
   code=se_unwind_codes64(&p,im,rf,lookup,&next,&est,&hd,&handler);
   /* Diagnostic walk only: never call handler or write a guest CONTEXT. */
  }else{code=rc;end=im?"bad_pdata":"outside_modules";n++;break;}
  if(code||p.error){end=p.error?"unreadable_stack_or_metadata":"unsupported_unwind";code=p.error?p.error:code;n++;break;}
  if(next.rsp<=x.rsp){end="nonprogressing_stack";n++;break;}
  x=next;
 }
 if(!x.rip)end="zero_return";
 fprintf(f,"{\"record\":\"stack_end\",\"tid\":\"%"PRIu64"\",\"reason\":",t->tid);se_stop_json64(f,end);fprintf(f,",\"code\":%d,\"frames\":%u}\n",code,n);return n;
}
/* Validate a real MSVC x64 complete-object locator before naming the receiver.
 * Strings stay private in the run dir. Unknown/invalid RTTI is just absent. */
static inline void se_stop_rtti64(FILE*f,const SeStopReport64*r){
 if(!r->call||!r->stop_cpu||!(r->call->valid&1)||!r->call->args[0])return;
 SeCpu p=se_stop_peek64(r->stop_cpu);uint64_t obj=r->call->args[0],vt=se_load(&p,obj,8);if(p.error||vt<8)return;
 uint64_t col=se_load(&p,vt-8,8);if(p.error||!col||col>UINT64_MAX-24)return;
 uint32_t sig=(uint32_t)se_load(&p,col,4),type=(uint32_t)se_load(&p,col+12,4),self=(uint32_t)se_load(&p,col+20,4);
 if(p.error||sig!=1||col<self||!type)return;uint64_t base=col-self;if(base>UINT64_MAX-type-16)return;
 const SeUnwindImage64*im=se_stop_image64(r,col);if(!im||im->image_base!=base||!se_stop_image64(r,base+type+16))return;
 char name[256];unsigned n=0;for(;n<sizeof(name)-1;n++){name[n]=(char)se_load(&p,base+type+16+n,1);if(p.error)return;if(!name[n])break;}name[n]=0;if(n==sizeof(name)-1)return;
 fprintf(f,"{\"record\":\"receiver_rtti\",\"object\":\"0x%"PRIx64"\",\"vtable\":\"0x%"PRIx64"\",\"name\":",obj,vt);se_stop_json64(f,name);fputs("}\n",f);
}
static inline uint64_t se_stop_le64(const uint8_t*p,unsigned n){uint64_t v=0;for(unsigned i=0;i<n;i++)v|=(uint64_t)p[i]<<(8*i);return v;}
static inline void se_stop_decode_arg64(FILE*f,const SeStopReport64*r,unsigned i,const SeStopArg64*a){
 if(!a||!(r->call->valid&(1u<<i)))return;uint64_t v=r->call->args[i];
 if(!strcmp(a->type,"DWORD")||!strcmp(a->type,"UINT32"))fprintf(f,",\"uint32\":%u",(uint32_t)v);
 else if(!strcmp(a->type,"FLOAT")){float x;uint32_t u=i<4?(uint32_t)se_stop_le64(r->call->xmm[i],4):(uint32_t)v;memcpy(&x,&u,4);char text[64];snprintf(text,sizeof text,"%a",(double)x);fputs(",\"float32\":",f);se_stop_json64(f,text);}
 else if(v&&(!strcmp(a->type,"LPCSTR")||!strcmp(a->type,"PCWSTR"))){
  SeCpu p=se_stop_peek64(r->stop_cpu);unsigned width=!strcmp(a->type,"PCWSTR")?2:1;char text[256];unsigned n=0;
  for(;n<sizeof(text)-1;n++){if(v>UINT64_MAX-n*width){p.error=SE_MEMORY;break;}unsigned c=(unsigned)se_load(&p,v+n*width,width);if(p.error)break;text[n]=c<128?(char)c:'?';if(!c)break;}text[n]=0;
  if(!p.error){fputs(",\"text_at_stop\":",f);se_stop_json64(f,text);fprintf(f,",\"text_truncated\":%s",n==sizeof(text)-1?"true":"false");}
 }else if(v&&!strcmp(a->type,"WAVEFORMATEX*")){
  SeCpu p=se_stop_peek64(r->stop_cpu);const uint8_t*b=se_ptr(&p,v,18,0);
  if(b){fprintf(f,",\"waveformat_at_stop\":{\"tag\":%u,\"channels\":%u,\"samples_per_sec\":%u,\"avg_bytes_per_sec\":%u,\"block_align\":%u,\"bits_per_sample\":%u,\"cb_size\":%u}",
   (unsigned)se_stop_le64(b,2),(unsigned)se_stop_le64(b+2,2),(unsigned)se_stop_le64(b+4,4),(unsigned)se_stop_le64(b+8,4),(unsigned)se_stop_le64(b+12,2),(unsigned)se_stop_le64(b+14,2),(unsigned)se_stop_le64(b+16,2));}
 }
}
static inline void se_stop_arguments64(FILE*f,const SeStopReport64*r){
 if(!r->call)return;const SeStopCall64*c=r->call;
 fprintf(f,"{\"record\":\"call\",\"target\":\"0x%"PRIx64"\",\"caller_pc\":\"0x%"PRIx64"\",\"entry_rsp\":\"0x%"PRIx64"\",\"name\":",c->target,c->pc,c->rsp);
 const char*name=r->signature?r->signature->name:se_stop_symbol64(r,c->target);if(name)se_stop_json64(f,name);else fputs("null",f);
 fprintf(f,",\"argument_snapshot\":\"dispatch_entry\",\"signature_known\":%s,\"xmm0_3_at_entry_memory_order\":[",r->signature?"true":"false");
 for(unsigned j=0;j<4;j++){fputs(j?",\"":"\"",f);for(unsigned k=0;k<16;k++)fprintf(f,"%02x",c->xmm[j][k]);fputc('"',f);}fputs("]}\n",f);
 for(unsigned i=0;i<c->count;i++){
  const SeStopArg64*a=r->signature&&i<r->signature->count?&r->signature->args[i]:NULL;
  fprintf(f,"{\"record\":\"argument\",\"index\":%u,\"valid\":%s,\"name\":",i,c->valid&(1u<<i)?"true":"false");if(a)se_stop_json64(f,a->name);else fputs("null",f);
  fputs(",\"type\":",f);se_stop_json64(f,a?a->type:"raw_win64_slot");fputs(",\"value\":",f);
  if(c->valid&(1u<<i))fprintf(f,"\"0x%016"PRIx64"\"",c->args[i]);else fputs("null",f);se_stop_decode_arg64(f,r,i,a);fputs("}\n",f);
 }
 se_stop_rtti64(f,r);
}
/* Decode the fixed-width frame transport metadata without mapping pixels. */
static inline void se_stop_frame_ring64(FILE*f,const char*path){
 int fd=path&&*path?open(path,O_RDONLY|O_NOFOLLOW|O_CLOEXEC):-1;
 int slot=-1;uint64_t frame=0;uint32_t seq=0;uint8_t h[64];struct stat st;
 if(fd>=0&&!fstat(fd,&st)&&S_ISREG(st.st_mode)&&st.st_size>=112&&pread(fd,h,sizeof h,0)==sizeof h){
  uint64_t bytes=se_stop_le64(h+24,8),offset=se_stop_le64(h+32,8),stride=se_stop_le64(h+40,8);
  uint64_t w=se_stop_le64(h+8,4),height=se_stop_le64(h+12,4),pitch=se_stop_le64(h+16,4);
  if(se_stop_le64(h,4)==0x5346524d&&se_stop_le64(h+4,4)==1&&se_stop_le64(h+20,4)==3&&w&&height&&w<=UINT32_MAX/4&&pitch==w*4&&bytes==pitch*height&&offset==64&&bytes<=((uint64_t)st.st_size-112)/3&&stride==16+bytes){
   for(unsigned i=0;i<3;i++){uint8_t a[16],b[4];uint64_t at=offset+i*stride;
    if(pread(fd,a,sizeof a,(off_t)at)!=sizeof a||pread(fd,b,sizeof b,(off_t)at)!=sizeof b)continue;
    uint32_t current=(uint32_t)se_stop_le64(a,4);uint64_t no=se_stop_le64(a+8,8);
    if(current&&!(current&1)&&current==se_stop_le64(b,4)&&no>=frame){slot=(int)i;frame=no;seq=current;}
   }
  }
 }
 if(fd>=0)close(fd);
 fputs(",\"frame_ring_slot\":",f);if(slot>=0)fprintf(f,"%d,\"frame_ring_frame\":\"%"PRIu64"\",\"frame_ring_sequence\":%u",slot,frame,seq);else fputs("null",f);
}
/* Discover existing nonempty PNG names only on a stop (bounded 100000 entries). No
 * image readback/allocation on the dispatch path. Frame SHM is a pointer to
 * the existing capture transport, not a claim that a new frame was captured. */
static inline void se_stop_artifacts64(FILE*f,const SeStopReport64*r){
 char last[256]={0};uint64_t max=0;DIR*d=opendir(".");if(d){struct dirent*e;unsigned seen=0;while((e=readdir(d))&&seen++<100000){
  unsigned long long frame;int used=0;if(sscanf(e->d_name,"se64-frame-%llu.png%n",&frame,&used)==1&&used==(int)strlen(e->d_name)&&frame>=max){struct stat st;if(!lstat(e->d_name,&st)&&S_ISREG(st.st_mode)&&st.st_size>0){max=frame;snprintf(last,sizeof last,"%s",e->d_name);}}
 }closedir(d);}
 fputs("{\"record\":\"artifacts\",\"last_png\":",f);if(last[0])se_stop_json64(f,last);else fputs("null",f);
 fputs(",\"frame_shm\":",f);const char*shm=getenv("SE64_FRAME_SHM");if(shm&&*shm)se_stop_json64(f,shm);else fputs("null",f);
 se_stop_frame_ring64(f,shm);
 fprintf(f,",\"readfile_calls_postprefix\":\"%"PRIu64"\",\"readfile_bytes_postprefix\":\"%"PRIu64"\",\"original_file_trace_records\":\"%"PRIu64"\"}\n",r->read_calls,r->read_bytes,r->trace_records);
}
static inline int se_stop_write64(FILE*f,const SeStopReport64*r){
 if(!f||!r||!r->stop_cpu)return -1;int saved=errno;
 fprintf(f,"{\"record\":\"stop\",\"schema\":\"se64-stopdump-v1\",\"tid\":\"%"PRIu64"\",\"status\":%d,\"reason\":",r->tid,r->status);se_stop_json64(f,r->reason);fputs(",\"consistency\":",f);se_stop_json64(f,r->consistency);fputs("}\n",f);
 se_stop_registers64(f,r->stop_cpu,r->tid);se_stop_arguments64(f,r);
 for(size_t i=0;i<r->thread_count;i++){const SeStopThread64*t=&r->threads[i];
  fprintf(f,"{\"record\":\"thread\",\"tid\":\"%"PRIu64"\",\"name\":",t->tid);se_stop_json64(f,t->name?t->name:"");fputs(",\"state\":",f);se_stop_json64(f,t->state);
  if(t->cpu)fprintf(f,",\"rip\":\"0x%"PRIx64"\",\"rsp\":\"0x%"PRIx64"\",\"cpu_error\":%d",t->cpu->rip,t->cpu->r[4],t->cpu->error);else fputs(",\"rip\":null,\"rsp\":null",f);fputs("}\n",f);se_stop_stack64(f,r,t);
 }
 if(r->ring){uint64_t n=r->ring->next,first=n>SE_SD_RING64?n-SE_SD_RING64:0;
  for(uint64_t i=first;i<n;i++){const SeStopEvent64*e=&r->ring->events[i&(SE_SD_RING64-1)];fprintf(f,"{\"record\":\"dispatch\",\"sequence\":\"%"PRIu64"\",\"target\":\"0x%"PRIx64"\",\"caller_pc\":\"0x%"PRIx64"\",\"rsp\":\"0x%"PRIx64"\",\"steps\":\"%"PRIu64"\"}\n",i,e->target,e->pc,e->rsp,e->steps);}
 }
 se_stop_artifacts64(f,r);fputs("{\"record\":\"end\",\"complete\":true}\n",f);int failed=ferror(f)||fflush(f);errno=saved;return failed?-1:0;
}
/* Refuse overwrite/symlinks; partial output lacks the final complete record.
 * File creation is diagnostic-only and never changes the guest stop result. */
static inline int se_stop_file64(const SeStopReport64*r,const char*dir,unsigned serial,char*path,size_t cap){
 int saved=errno,rc=-1;
 if(!dir||!dir[0])dir=".";
 int n=snprintf(path,cap,"%s/stopdump-%"PRIu64"-%u.jsonl",dir,r->tid,serial);if(n<0||(size_t)n>=cap){errno=saved;return -1;}
 int fd=open(path,O_WRONLY|O_CREAT|O_EXCL|O_NOFOLLOW|O_CLOEXEC,0644);
 if(fd<0&&errno==EEXIST)rc=-2;
 if(fd>=0){FILE*f=fdopen(fd,"w");if(f){rc=se_stop_write64(f,r);if(fclose(f))rc=-1;}else close(fd);}
 errno=saved;return rc;
}
#endif
