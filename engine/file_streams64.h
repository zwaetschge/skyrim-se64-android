/* Native synchronous bounded UCRT fopen_s/fclose under declared mapped roots.
 * The guest FILE** slot receives an opaque full64 stream token; the native FILE*
 * stays host-side in this registry and is never exposed as a guest pointer.
 * The read-only "r"/"rb"/"rt" profile opens native streams via the file_handles64 path
 * mapping. fgets applies the UCRT text-mode read translation for "r"/"rt" and
 * _Fiopen without binary (CRLF->LF, lone CR kept, Ctrl-Z ends input); "rb" is exact. Write,
 * append, update, wide/encoding modes outside the profiles below remain
 * explicit stops. errno_t (MSVC values) returns in RAX; a failing open also
 * stores it in the guest CRT errno cell (SeCrt base+CRT_ERRNO) and LastError
 * mirrors the Win32 cause; success preserves both. No Windows UCRT DLL is
 * executed or claimed as oracle.
 * round21:se64-vb-createdira fopen_s gains an opt-in SAVE-WRITER profile
 * (SeStreams64.save_writer): "w"/"wb"/"wt" and "a"/"ab"/"at" open real native
 * writer streams only when the joined ANSI path is inside the declared Skyrim
 * save profile and satisfies the SE_SAVE_PATH_WRITE policy (the Saves subtree
 * or the Skyrim.ini/SkyrimPrefs.ini leafs). Write/append opens outside that
 * profile keep the explicit stop; the read profile is unchanged.
 * Existing-file binary update "r+b"/"rb+" uses the same opt-in/save scope,
 * O_RDWR without create/truncate, and binary read/write/positioning services.
 */
#ifndef SE64_FILE_STREAMS64_H
#define SE64_FILE_STREAMS64_H
#include "file_handles64.h"
#include "save_scope64.h"
#include <stdio.h>
/* MaxStdio parity (SSE Engine Fixes): raise UCRT FILE* stream registry cap
 * from 32 to 2048 (matching SSE Engine Fixes MaxStdio=2048; native RLIMIT_NOFILE
 * is raised to 65536 / floor 8192 in se64_process_limits.h). Prevents capacity
 * stops when mods open >32 concurrent plugins/streams. */
enum{SE_STREAM64_MAX=2048};
enum{SE_STREAM64_UPDATE_BINARY=2}; /* writer field: 0 read, 1 write, 2 update */
#define SE_STREAM64_BASE UINT64_C(0x7b00000000)
/* round21:se64-glm-stdio writer/append opens (opt-in via SeStreams64.writable)
 * and the logical (translated) offset a text-mode ftell reports. */
/* round21:se64-glm-stdio3 _lock_file/_unlock_file state: one recursive lock per
 * stream, held by the guest turn (the SeCpu address identifies it). */
typedef struct{uint64_t token;FILE*stream;int text;int writer;int text_eof;uint64_t logical;uint64_t lock_owner;uint32_t lock_count;}SeStream64Entry;
typedef struct{const SeFolders64*folders;pthread_mutex_t gate;SeStream64Entry streams[SE_STREAM64_MAX];uint64_t sequence;unsigned count;int writable;
 int save_writer; /* round21:se64-vb-createdira opt-in save-writer profile of se_fopen_s_import */
 struct{uint64_t owner;uint32_t count;}locks[3];}SeStreams64;
static inline int se_stream64_setup(SeStreams64*s,const SeFolders64*folders){
 if(!s||!folders)return-1;memset(s,0,sizeof(*s));s->folders=folders;return pthread_mutex_init(&s->gate,NULL);
}
/* Call only after all users quiesce: closes the native streams it still owns. */
static inline void se_stream64_destroy(SeStreams64*s){
 for(unsigned i=0;i<s->count;++i)fclose(s->streams[i].stream);pthread_mutex_destroy(&s->gate);memset(s,0,sizeof(*s));
}
/* Win32 cause to errno_t (MSVC ENOENT2/EACCES13/EMFILE24/ENAMETOOLONG38). */
static inline uint32_t se_stream_errno(uint32_t win32){
 switch(win32){case 2:case 3:return 2;case 5:return 13;case 4:return 24;case 206:return 38;default:return 0;}
}
static inline int se_stream64_return(SeCpu*c,SeStreams64*s,SeCrt*crt,uint32_t win32,FILE*stream){
 if(stream)fclose(stream);uint32_t code=se_stream_errno(win32);if(!code)return c->error=SE_TARGET;
 se_store(c,crt->base+CRT_ERRNO,code,4);if(c->error)return c->error; /* failing opens set the guest CRT errno like _dosmaperr */
 se_win_error(c,win32);return c->error?c->error:se_crt_return(c,code);
}
/* Resolve guest stream path, redirecting ControlMap_Custom.txt to the writable
 * Skyrim profile directory so in-game Settings -> Controls persists cleanly. */
static inline int se_stream64_folder_parent(SeCpu*c,const SeFolders64*folders,uint64_t name,char leaf[260],uint32_t*error){
 char path[260];*error=0;size_t n=0;
 for(;n<sizeof(path);++n){uint64_t a=name+n;if(a<name)return c->error=SE_MEMORY,-1;path[n]=(char)se_load(c,a,1);if(c->error)return -1;if(!path[n])break;}
 if(n==sizeof(path))return c->error=SE_TARGET,-1;
 for(size_t i=0;i<n;++i)if(path[i]=='/')path[i]='\\';
 if(se_save_path_is_controlmap_game64(path)&&se_folders_has_documents64(folders)){
  return se_folder_parent_path(c,folders,SE_SAVE_CONTROLMAP_PROFILE_PATH64,leaf,error);
 }
 return se_folder_parent_path(c,folders,path,leaf,error);
}
/* Open an existing regular file read-only under the mapped roots. Returns 0 with
 * *token, 1 with a Win32 cause (and possibly a stream to close), -1 on c->error. */
static inline int se_stream64_open_read(SeCpu*c,SeStreams64*s,uint64_t name,uint64_t*token,uint32_t*win32,FILE**leftover,int text){
 char leaf[260];uint32_t error;int parent=se_stream64_folder_parent(c,s->folders,name,leaf,&error);if(c->error)return -1;
 if(parent<0){*win32=error;return 1;}
 if(pthread_mutex_lock(&s->gate)){close(parent);c->error=SE_TRAP;return -1;}
 if(s->count==SE_STREAM64_MAX||s->sequence==UINT32_MAX){se_capacity_stop64(c,s->sequence==UINT32_MAX?"file_streams_tokens":"file_streams",s->sequence==UINT32_MAX?s->sequence:s->count,s->sequence==UINT32_MAX?UINT32_MAX:SE_STREAM64_MAX,1);pthread_mutex_unlock(&s->gate);close(parent);return -1;}
 int fd=openat(parent,leaf,O_RDONLY|O_NOFOLLOW|O_CLOEXEC);int failure=errno;close(parent);
 if(fd<0){pthread_mutex_unlock(&s->gate);*win32=failure==ENOENT?2:se_directory_error(failure);return 1;}
 struct stat status;if(fstat(fd,&status)||!S_ISREG(status.st_mode)){pthread_mutex_unlock(&s->gate);close(fd);*win32=5;return 1;}
 FILE*stream=fdopen(fd,"rb");
 if(!stream){pthread_mutex_unlock(&s->gate);*win32=(errno==EMFILE||errno==ENFILE)?4:0;close(fd);return 1;}
 *token=SE_STREAM64_BASE+(++s->sequence);s->streams[s->count++]=(SeStream64Entry){*token,stream,text};pthread_mutex_unlock(&s->gate);return 0;
}
/* round21:se64-glm-stdio writer/append open (moved unchanged from
 * file_streams_ext64.h so the fopen_s save-writer profile shares it):
 * O_CREAT|O_TRUNC (or O_APPEND) under the mapped roots, writer stream token. */
static inline int se_stream64_open_write(SeCpu*c,SeStreams64*s,uint64_t name,uint64_t*token,uint32_t*win32,FILE**leftover,int text,int append){
 char leaf[260];uint32_t error;int parent=se_stream64_folder_parent(c,s->folders,name,leaf,&error);if(c->error)return -1;
 if(parent<0){*win32=error;return 1;}
 if(pthread_mutex_lock(&s->gate)){close(parent);c->error=SE_TRAP;return -1;}
 if(s->count==SE_STREAM64_MAX||s->sequence==UINT32_MAX){se_capacity_stop64(c,s->sequence==UINT32_MAX?"file_streams_tokens":"file_streams",s->sequence==UINT32_MAX?s->sequence:s->count,s->sequence==UINT32_MAX?UINT32_MAX:SE_STREAM64_MAX,1);pthread_mutex_unlock(&s->gate);close(parent);return -1;}
 int flags=O_WRONLY|O_CREAT|O_CLOEXEC|(append?O_APPEND:O_TRUNC);
 int fd=openat(parent,leaf,flags,0644);int failure=errno;close(parent);
 if(fd<0){pthread_mutex_unlock(&s->gate);*win32=failure==ENOENT?3:se_directory_error(failure);if(!*win32)*win32=5;return 1;}
 FILE*stream=fdopen(fd,append?"ab":"wb");
 if(!stream){pthread_mutex_unlock(&s->gate);*win32=(errno==EMFILE||errno==ENFILE)?4:0;close(fd);return 1;}
 *token=SE_STREAM64_BASE+(++s->sequence);s->streams[s->count++]=(SeStream64Entry){*token,stream,text,1,0};pthread_mutex_unlock(&s->gate);return 0;
}
/* Existing-file binary update, opt-in through the same save scope as writers.
 * fopen_s "r+b"/"rb+": never create, truncate or append. Keep native stdio
 * positioning/flush transitions rather than maintaining a second file image.
 * Reference: Microsoft Learn fopen_s, _wfopen_s (r+ requires an existing file). */
static inline int se_stream64_open_update(SeCpu*c,SeStreams64*s,uint64_t name,uint64_t*token,uint32_t*win32,FILE**leftover){
 char leaf[260];uint32_t error;int parent=se_stream64_folder_parent(c,s->folders,name,leaf,&error);if(c->error)return -1;
 if(parent<0){*win32=error;return 1;}
 if(pthread_mutex_lock(&s->gate)){close(parent);c->error=SE_TRAP;return -1;}
 if(s->count==SE_STREAM64_MAX||s->sequence==UINT32_MAX){se_capacity_stop64(c,s->sequence==UINT32_MAX?"file_streams_tokens":"file_streams",s->sequence==UINT32_MAX?s->sequence:s->count,s->sequence==UINT32_MAX?UINT32_MAX:SE_STREAM64_MAX,1);pthread_mutex_unlock(&s->gate);close(parent);return -1;}
 int fd=openat(parent,leaf,O_RDWR|O_CLOEXEC|O_NOFOLLOW);int failure=errno;close(parent);
 if(fd<0){pthread_mutex_unlock(&s->gate);*win32=failure==ENOENT?2:se_directory_error(failure);if(!*win32)*win32=5;return 1;}
 struct stat status;if(fstat(fd,&status)||!S_ISREG(status.st_mode)){pthread_mutex_unlock(&s->gate);close(fd);*win32=5;return 1;}
 FILE*stream=fdopen(fd,"r+b");
 if(!stream){pthread_mutex_unlock(&s->gate);*win32=(errno==EMFILE||errno==ENFILE)?4:0;close(fd);return 1;}
 *token=SE_STREAM64_BASE+(++s->sequence);s->streams[s->count++]=(SeStream64Entry){*token,stream,0,SE_STREAM64_UPDATE_BINARY,0};pthread_mutex_unlock(&s->gate);return 0;
}
static inline int se_fopen_s_import(SeCpu*c,SeStreams64*s,SeCrt*crt){
 uint64_t out=se_winarg(c,0),name=se_winarg(c,1),mode=se_winarg(c,2);if(c->error)return c->error;
 if(!crt)return c->error=SE_TARGET;
 if(!out||!name||!mode||!s||!s->folders)return c->error=SE_TRAP; /* NULL args are the original invalid-parameter path, not modeled here */
 char modes[8];unsigned m=0;
 for(;m<sizeof(modes);++m){uint64_t a=mode+m;if(a<mode)return c->error=SE_MEMORY;modes[m]=(char)se_load(c,a,1);if(c->error)return c->error;if(!modes[m])break;}
 if(m==sizeof(modes))return c->error=SE_TARGET;
 int reads=!strcmp(modes,"r")||!strcmp(modes,"rb")||!strcmp(modes,"rt");
 int appends=!strcmp(modes,"a")||!strcmp(modes,"ab")||!strcmp(modes,"at");
 int writes=!strcmp(modes,"w")||!strcmp(modes,"wb")||!strcmp(modes,"wt");
 int updates=!strcmp(modes,"r+b")||!strcmp(modes,"rb+");
 if(!reads&&!writes&&!appends&&!updates)return c->error=SE_TARGET; /* other updates, ccs=, wide encodings stop */
 if(reads){
  if(!se_ptr(c,out,8,1))return c->error; /* validate before native open; a provider stop leaves output untouched */
  uint64_t token;uint32_t win32;FILE*leftover=NULL;int rc=se_stream64_open_read(c,s,name,&token,&win32,&leftover,strcmp(modes,"rb")!=0);if(rc<0)return c->error;
  if(rc){se_store(c,out,0,8);return c->error?c->error:se_stream64_return(c,s,crt,win32,leftover);}
  se_store(c,out,token,8);return c->error?c->error:se_crt_return(c,0); /* success leaves LastError untouched */
 }
 /* round21:se64-vb-createdira save-writer profile: write/append opens need the registry opt-in and
  * must land inside the declared Skyrim save profile in the SE_SAVE_PATH_WRITE scope (Saves subtree
  * or the ini leafs). The policy gate runs before the slot store, so a denial leaves all guest
  * state unchanged; write/append paths outside the profile keep the explicit stop. */
 if(!s->save_writer)return c->error=SE_TARGET;
 char path[260];size_t n=0;
 for(;;++n){if(n==sizeof(path))return c->error=SE_TARGET;uint64_t a=name+n;if(a<name)return c->error=SE_MEMORY;path[n]=(char)se_load(c,a,1);if(c->error)return c->error;if(!path[n])break;}
 char scoped[SE_SAVE_SCOPE_PATH_MAX];
 for(size_t i=0;i<=n;++i)scoped[i]=path[i]=='/'?'\\':path[i];
 if(se_save_scope_joined64(c,scoped,SE_SAVE_PATH_WRITE))return c->error;
 if(!se_ptr(c,out,8,1))return c->error; /* validate before native open; a provider stop leaves output untouched */
 if(updates){ /* Preflight every guest output before an update stream can exist. */
  if(!se_ptr(c,c->r[4],8,0))return c->error;
  if(crt->base>UINT64_MAX-CRT_ERRNO)return c->error=SE_MEMORY;
  if(!se_ptr(c,crt->base+CRT_ERRNO,4,1))return c->error;
 }
 uint64_t token;uint32_t win32;FILE*leftover=NULL;int rc=updates?se_stream64_open_update(c,s,name,&token,&win32,&leftover):se_stream64_open_write(c,s,name,&token,&win32,&leftover,strcmp(modes,"wb")&&strcmp(modes,"ab"),appends);
 if(rc<0)return c->error;
 if(rc&&updates&&!se_stream_errno(win32)){if(leftover)fclose(leftover);return c->error=SE_TARGET;}
 if(rc){se_store(c,out,0,8);return c->error?c->error:se_stream64_return(c,s,crt,win32,leftover);}
 se_store(c,out,token,8);return c->error?c->error:se_crt_return(c,0); /* success leaves LastError untouched */
}
/* UCRT std::_Fiopen(name, openmode, prot) read profile (MS STL fiopen.cpp): valid
 * modes in / in|binary (after _Nocreate->in, ate removed) map to _fsopen "r"/"rb";
 * ate seeks to the end. Write/append/trunc/noreplace modes and share modes other
 * than _SH_DENYNO stop. Failure returns NULL with errno/LastError like _fsopen. */
static inline int se_fiopen_import(SeCpu*c,SeStreams64*s,SeCrt*crt){
 uint64_t name=se_winarg(c,0);uint32_t mode=(uint32_t)se_winarg(c,1);int32_t prot=(int32_t)(uint32_t)se_winarg(c,2);if(c->error)return c->error;
 if(!crt||!s||!s->folders||!name||prot!=0x40)return c->error=SE_TARGET;
 int at_end=!!(mode&4);if(mode&0x40)mode|=1;if(mode&8)mode|=2;mode&=~UINT32_C(0x44);
 if(mode!=1&&mode!=0x21)return c->error=SE_TARGET;
 uint64_t token;uint32_t win32;FILE*leftover=NULL;int rc=se_stream64_open_read(c,s,name,&token,&win32,&leftover,mode==1);if(rc<0)return c->error;
 if(rc){if(leftover)fclose(leftover);uint32_t code=se_stream_errno(win32);if(!code)return c->error=SE_TARGET;se_store(c,crt->base+CRT_ERRNO,code,4);if(c->error)return c->error;se_win_error(c,win32);return c->error?c->error:se_crt_return(c,0);}
 if(at_end){if(pthread_mutex_lock(&s->gate))return c->error=SE_TRAP;FILE*f=NULL;for(unsigned i=0;i<s->count;++i)if(s->streams[i].token==token)f=s->streams[i].stream;int bad=!f||fseeko(f,0,SEEK_END);pthread_mutex_unlock(&s->gate);if(bad)return c->error=SE_TARGET;}
 return se_crt_return(c,token);
}
/* fgets(buffer,count,stream): up to count-1 chars, stops after LF; NULL on EOF before any
 * char (buffer untouched) or native read error. count<2 and foreign tokens stop. */
static inline int se_fgets_import(SeCpu*c,SeStreams64*s){
 uint64_t buffer=se_winarg(c,0),token=se_winarg(c,2);int32_t count=(int32_t)(uint32_t)se_winarg(c,1);if(c->error)return c->error;
 if(!s||!buffer||count<2)return c->error=SE_TARGET;
 uint8_t*out=se_ptr(c,buffer,(size_t)count,1);if(c->error)return c->error;
 if(pthread_mutex_lock(&s->gate))return c->error=SE_TRAP;
 int index=-1;for(unsigned i=0;i<s->count;++i)if(s->streams[i].token==token){index=(int)i;break;}
 if(index<0){pthread_mutex_unlock(&s->gate);return c->error=SE_TARGET;}
 FILE*f=s->streams[index].stream;int text=s->streams[index].text;size_t n=0;int failed=0;
 while(n+1<(size_t)count){
  int ch=getc(f);if(ch==EOF){failed=ferror(f);break;}
  if(text&&ch==0x1a){ungetc(ch,f);break;}
  if(text&&ch=='\r'){int next=getc(f);if(next=='\n')ch='\n';else if(next!=EOF)ungetc(next,f);else if(ferror(f)){failed=1;break;}}
  out[n++]=(uint8_t)ch;if(ch=='\n')break;
 }
 s->streams[index].logical+=n; /* round21:se64-glm-stdio text-mode ftell offset */
 pthread_mutex_unlock(&s->gate);
 if(failed||!n)return se_crt_return(c,0);
 out[n]=0;return se_crt_return(c,buffer);
}
static inline int se_fclose_import(SeCpu*c,SeStreams64*s){
 uint64_t token=se_winarg(c,0);if(c->error)return c->error;
 if(!s||!token)return c->error=SE_TARGET; /* fclose(NULL)/foreign pointers are undefined in the original; no graceful EBADF invented */
 if(pthread_mutex_lock(&s->gate))return c->error=SE_TRAP;
 int index=-1;for(unsigned i=0;i<s->count;++i)if(s->streams[i].token==token){index=(int)i;break;}
 if(index<0){pthread_mutex_unlock(&s->gate);return c->error=SE_TARGET;} /* narrowed/forged tokens must not match a live stream */
 FILE*stream=s->streams[index].stream;
 if(s->streams[index].lock_count){pthread_mutex_unlock(&s->gate);return c->error=SE_TARGET;} /* round21:se64-glm-stdio3 closing a locked file stops */
 s->streams[index]=s->streams[--s->count];
 int result=fclose(stream);pthread_mutex_unlock(&s->gate);
 if(result)return c->error=SE_TARGET;return se_crt_return(c,0);
}
#endif
