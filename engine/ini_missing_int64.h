/* Actual owned-file/missing-key branch of GetPrivateProfileIntA.
 * Read real ordinary INI bytes under declared roots, ASCII case-insensitive
 * section/key lookup, DWORD default. Present values stop explicitly: integer
 * conversion, registry IniFileMapping, BOM/Unicode and writes are not covered.
 */
#ifndef SE64_INI_MISSING_INT64_H
#define SE64_INI_MISSING_INT64_H
#include "directory64.h"
#include <stdlib.h>
static inline int se_ini_name(SeCpu*c,uint64_t address,char out[256]){
 if(!address)return c->error=SE_TARGET;
 for(size_t i=0;i<256;++i){if(address+i<address)return c->error=SE_MEMORY;unsigned x=(unsigned)se_load(c,address+i,1);if(c->error)return c->error;if(x>127)return c->error=SE_TARGET;out[i]=(char)x;if(!x)return i?0:(c->error=SE_TARGET);}
 return c->error=SE_TARGET;
}
/* Opt-in prefs override (bisect aid). If the file se64.prefs.ini exists in the
 * process cwd (= the run dir, where ./Documents lives) at the first INI call,
 * it is snapshotted once (regular, <=1MiB, plain ASCII, no NUL/BOM) and every
 * guest INI read of a file whose leaf is SkyrimPrefs.ini (ASCII case-insensitive)
 * is answered from that snapshot; the installed Documents copy is never opened.
 * WritePrivateProfileStringA to SkyrimPrefs.ini is dropped (reported success)
 * while active, so neither the Documents copy nor the override file changes.
 * Absent file: no guest bytes are read, behaviour is unchanged. */
#include <pthread.h>
typedef struct{uint8_t*data;size_t size;int active;}SePrefsOverride64;
static SePrefsOverride64 se_prefs_override64_state;
static pthread_once_t se_prefs_override64_once=PTHREAD_ONCE_INIT;
#ifndef SE64_PREFS_OVERRIDE_FILE64
#define SE64_PREFS_OVERRIDE_FILE64 "se64.prefs.ini"
#endif
static void se_prefs_override64_load(void){
 int fd=open(SE64_PREFS_OVERRIDE_FILE64,O_RDONLY|O_NOFOLLOW|O_CLOEXEC);if(fd<0)return;
 struct stat st;uint8_t*data=NULL;size_t size=0,offset=0;const char*why=NULL;
 if(fstat(fd,&st)||!S_ISREG(st.st_mode)||st.st_size<0||st.st_size>1048576)why="not a regular file <=1MiB";
 else{size=(size_t)st.st_size;data=malloc(size?size:1);if(!data)why="no memory";}
 while(!why&&offset<size){ssize_t n=read(fd,data+offset,size-offset);if(n<0&&errno==EINTR)continue;if(n<=0){why="short read";break;}offset+=(size_t)n;}
 close(fd);
 if(!why){for(size_t i=0;i<size;++i)if(!data[i]||data[i]>127){why="non-ASCII, NUL or BOM byte";break;}}
 if(why){free(data);fprintf(stderr,"nt64 control prefs_override=0 rejected=%s path=%s\n",why,SE64_PREFS_OVERRIDE_FILE64);return;}
 se_prefs_override64_state=(SePrefsOverride64){data,size,1};
 fprintf(stderr,"nt64 control prefs_override=1 bytes=%llu path=%s\n",(unsigned long long)size,SE64_PREFS_OVERRIDE_FILE64);
}
/* 1 = filename is SkyrimPrefs.ini and the override is active; 0 = normal path. */
static inline int se_prefs_override64_match(SeCpu*c,uint64_t filename){
 pthread_once(&se_prefs_override64_once,se_prefs_override64_load);
 if(!se_prefs_override64_state.active||!filename)return 0;
 char name[260];size_t n;for(n=0;n<sizeof name;++n){if(filename+n<filename)return 0;name[n]=(char)se_load(c,filename+n,1);if(c->error)return 0;if(!name[n])break;}
 if(n==sizeof name)return 0;const char*base=name;for(size_t i=0;i<n;++i)if(name[i]=='\\'||name[i]=='/')base=name+i+1;
 return strlen(base)==15&&se_folder_ascii_n_equal(base,"SkyrimPrefs.ini",15);
}
/* Opt-in custom INI overlay (se64.custom.ini in cwd/run dir). Snapshotted once
 * like se64.prefs.ini (regular, <=1MiB, plain ASCII, no NUL/BOM). When present:
 * - SkyrimCustom.ini reads are answered directly from the snapshot (returns 2).
 * - Skyrim.ini reads check the snapshot first as a key-level overlay (returns 1),
 *   falling through to the installed Skyrim.INI for any key not in se64.custom.ini.
 * Absent file: active=0, zero guest bytes read, strict cold prefix unchanged. */
static SePrefsOverride64 se_custom_override64_state;
static pthread_once_t se_custom_override64_once=PTHREAD_ONCE_INIT;
#ifndef SE64_CUSTOM_OVERRIDE_FILE64
#define SE64_CUSTOM_OVERRIDE_FILE64 "se64.custom.ini"
#endif
static void se_custom_override64_load(void){
 int fd=open(SE64_CUSTOM_OVERRIDE_FILE64,O_RDONLY|O_NOFOLLOW|O_CLOEXEC);if(fd<0)return;
 struct stat st;uint8_t*data=NULL;size_t size=0,offset=0;const char*why=NULL;
 if(fstat(fd,&st)||!S_ISREG(st.st_mode)||st.st_size<0||st.st_size>1048576)why="not a regular file <=1MiB";
 else{size=(size_t)st.st_size;data=malloc(size?size:1);if(!data)why="no memory";}
 while(!why&&offset<size){ssize_t n=read(fd,data+offset,size-offset);if(n<0&&errno==EINTR)continue;if(n<=0){why="short read";break;}offset+=(size_t)n;}
 close(fd);
 if(!why){for(size_t i=0;i<size;++i)if(!data[i]||data[i]>127){why="non-ASCII, NUL or BOM byte";break;}}
 if(why){free(data);fprintf(stderr,"nt64 control custom_ini_override=0 rejected=%s path=%s\n",why,SE64_CUSTOM_OVERRIDE_FILE64);return;}
 se_custom_override64_state=(SePrefsOverride64){data,size,1};
 fprintf(stderr,"nt64 control custom_ini_override=1 bytes=%llu path=%s\n",(unsigned long long)size,SE64_CUSTOM_OVERRIDE_FILE64);
}
static inline int se_custom_override64_match(SeCpu*c,uint64_t filename){
 pthread_once(&se_custom_override64_once,se_custom_override64_load);
 if(!se_custom_override64_state.active||!filename)return 0;
 char name[260];size_t n;for(n=0;n<sizeof name;++n){if(filename+n<filename)return 0;name[n]=(char)se_load(c,filename+n,1);if(c->error)return 0;if(!name[n])break;}
 if(n==sizeof name)return 0;const char*base=name;for(size_t i=0;i<n;++i)if(name[i]=='\\'||name[i]=='/')base=name+i+1;
 size_t blen=strlen(base);
 if(blen==16&&se_folder_ascii_n_equal(base,"SkyrimCustom.ini",16))return 2;
 if(blen==10&&se_folder_ascii_n_equal(base,"Skyrim.ini",10))return 1;
 return 0;
}
static inline int se_ini_equal(const uint8_t*data,size_t length,const char*name){
 return strlen(name)==length&&se_folder_ascii_n_equal((const char*)data,name,length);
}
static inline int se_ini_key_present(const uint8_t*data,size_t size,const char*section,const char*key){
 int selected=0;
 for(size_t start=0;start<size;){size_t end=start;while(end<size&&data[end]!='\n')++end;size_t a=start,b=end;while(a<b&&(data[a]==' '||data[a]=='\t'||data[a]=='\r'))++a;while(b>a&&(data[b-1]==' '||data[b-1]=='\t'||data[b-1]=='\r'))--b;
  if(a<b&&data[a]!=';'){
   if(data[a]=='['){size_t close=a+1;while(close<b&&data[close]!=']')++close;selected=close<b&&se_ini_equal(data+a+1,close-a-1,section);}
   else if(selected){size_t equals=a;while(equals<b&&data[equals]!='=')++equals;if(equals<b){size_t last=equals;while(last>a&&(data[last-1]==' '||data[last-1]=='\t'))--last;if(se_ini_equal(data+a,last-a,key))return 1;}}
  }
  start=end+(end<size);
 }
 return 0;
}
static inline int se_ini_probe_missing(SeCpu*c,const SeFolders64*folders,uint64_t section_guest,uint64_t key_guest,uint64_t filename,int*file_present){
 if(file_present)*file_present=0;
 if(c->error)return c->error;
 char section[256],key[256];if(se_ini_name(c,section_guest,section)||se_ini_name(c,key_guest,key))return c->error;
 if(!folders||!filename)return c->error=SE_TARGET;SeFolders64 mapping=*folders;mapping.flags|=SE_FOLDER_ASCII_CASEFOLD;
 if(se_prefs_override64_match(c,filename)){if(file_present)*file_present=1;if(se_ini_key_present(se_prefs_override64_state.data,se_prefs_override64_state.size,section,key))return c->error=SE_TARGET;return 0;}if(c->error)return c->error;
 {int cm=se_custom_override64_match(c,filename);if(c->error)return c->error;
  if(cm==2){if(file_present)*file_present=1;if(se_ini_key_present(se_custom_override64_state.data,se_custom_override64_state.size,section,key))return c->error=SE_TARGET;return 0;}
  if(cm==1&&se_ini_key_present(se_custom_override64_state.data,se_custom_override64_state.size,section,key)){if(file_present)*file_present=1;return c->error=SE_TARGET;}}
 char leaf[260];uint32_t error;int parent=se_folder_parent(c,&mapping,filename,leaf,&error);if(c->error)return c->error;
 if(parent<0){if(error!=2&&error!=3)return c->error=SE_TARGET;return 0;}
 int fd=openat(parent,leaf,O_RDONLY|O_NOFOLLOW|O_CLOEXEC);int failure=errno;close(parent);
 if(fd<0){if(failure!=ENOENT)return c->error=SE_TARGET;return 0;}
 if(file_present)*file_present=1;
 struct stat st;if(fstat(fd,&st)||!S_ISREG(st.st_mode)||st.st_size<0||st.st_size>1048576){close(fd);return c->error=SE_TARGET;}
 size_t size=(size_t)st.st_size;uint8_t*bytes=malloc(size?size:1);if(!bytes){close(fd);return c->error=SE_MEMORY;}size_t offset=0;
 while(offset<size){ssize_t count=read(fd,bytes+offset,size-offset);if(count<0&&errno==EINTR)continue;if(count<=0){free(bytes);close(fd);return c->error=SE_TARGET;}offset+=(size_t)count;}
 uint8_t extra;ssize_t tail=read(fd,&extra,1);int closed=close(fd);if(tail!=0||closed||memchr(bytes,0,size)||(size>=2&&((bytes[0]==0xff&&bytes[1]==0xfe)||(bytes[0]==0xfe&&bytes[1]==0xff)))||(size>=3&&bytes[0]==0xef&&bytes[1]==0xbb&&bytes[2]==0xbf)){free(bytes);return c->error=SE_TARGET;}
 int present=se_ini_key_present(bytes,size,section,key);free(bytes);if(present)return c->error=SE_TARGET;
 return 0;
}
static inline int se_ini_missing_int_a_import(SeCpu*c,const SeFolders64*folders){
 uint64_t section=se_winarg(c,0),key=se_winarg(c,1),raw_default=se_winarg(c,2),filename=se_winarg(c,3);if(c->error)return c->error;
 if(se_ini_probe_missing(c,folders,section,key,filename,NULL))return c->error;
 return se_crt_return(c,(uint32_t)raw_default);
}
/* Fallback strings have no4096-byte API maximum. Preflight to NUL, trim
 * trailing spaces, and snapshot only the bytes actually returned. */
static inline int se_ini_default_string64(SeCpu*c,uint64_t fallback,uint8_t*out,uint32_t capacity){
 size_t length=0,trimmed=0;
 if(fallback)for(;;){
  if(fallback+length<fallback)return c->error=SE_MEMORY;
  unsigned ch=(unsigned)se_load(c,fallback+length,1);if(c->error)return c->error;
  if(!ch)break;++length;if(ch!=' ')trimmed=length;
 }
 size_t copied=trimmed<capacity-1?trimmed:capacity-1;
 uint8_t*text=copied?malloc(copied):NULL;if(copied&&!text)return c->error=SE_MEMORY;
 for(size_t i=0;i<copied;++i)text[i]=(uint8_t)se_load(c,fallback+i,1);
 if(copied)memcpy(out,text,copied);free(text);out[copied]=0;
 return se_crt_return(c,(uint32_t)copied);
}
static inline int se_ini_missing_string_a_import(SeCpu*c,const SeFolders64*folders){
 uint64_t section=se_winarg(c,0),key=se_winarg(c,1),fallback=se_winarg(c,2),buffer=se_winarg(c,3);uint32_t capacity=(uint32_t)se_winarg(c,4);uint64_t filename=se_winarg(c,5);if(c->error)return c->error;
 if(!buffer||!capacity)return c->error=SE_TARGET;
 uint8_t*out=se_ptr(c,buffer,capacity,1);if(!out)return c->error;
 int present=0;if(se_ini_probe_missing(c,folders,section,key,filename,&present))return c->error;
 if(!present){se_win_error(c,2);if(c->error)return c->error;}
 return se_ini_default_string64(c,fallback,out,capacity);
}
#endif
