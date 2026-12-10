/* Native synchronous READ-only regular files under declared mapped roots.
 * Full64 opaque handles; all Win32 DWORD arguments narrow explicitly.
 * OPEN_EXISTING/GENERIC_READ/FILE_SHARE_READ, NULL security/template and
 * NORMAL/SEQUENTIAL_SCAN hints and retained OVERLAPPED mode. Readonly
 * OVERLAPPED+NO_BUFFERING opens prefer native direct I/O, with an explicit
 * 512-byte guest-sector profile in file_async64.h. Extended I/O
 * uses file_apc64.h; devices and plain overlapped Read/WriteFile remain stops.
 * Sharing among these readonly opens is real. Opt-in writable profile:
 * GENERIC_WRITE+CREATE_ALWAYS (183 when it existed, truncated) and WriteFile;
 * any open of a file already open with a writer involved stops explicitly
 * (Win32 share-mode conflicts are not modeled).
 * Owner destroys this process registry only after all its users quiesce.
 */
#ifndef SE64_FILE_HANDLES64_H
#define SE64_FILE_HANDLES64_H
#include "app_lifecycle64.h"
#include "directory64.h"
#include "file_attributes64.h"
#include "save_scope64.h"
#include <pthread.h>
/* Measured native Windows20348 device profile: logical sectors512, device
 * buffer alignment DWORD (FILE_ALIGNMENT_INFORMATION mask3). Buffer alignment
 * is a device property, not the physical/logical sector size. The native
 * transfer uses an owned aligned bounce buffer independently of guest VAs.
 * A stricter device profile can be compiled explicitly for regression tests. */
#ifndef SE_FILE64_BUFFER_ALIGNMENT_MASK64
#define SE_FILE64_BUFFER_ALIGNMENT_MASK64 3u
#endif
#if SE_FILE64_BUFFER_ALIGNMENT_MASK64 > 4095u || (SE_FILE64_BUFFER_ALIGNMENT_MASK64 & (SE_FILE64_BUFFER_ALIGNMENT_MASK64+1u))
#error unsupported_file_device_buffer_alignment
#endif
enum{SE_FILE64_MAX=1024};
#define SE_FILE64_BASE UINT64_C(0x7900000000)
/* FILE_FLAG_OVERLAPPED is retained explicitly. Extended regular-file I/O
 * uses explicit offsets + APC completion; ordinary synchronous Read/WriteFile
 * on these handles stops until their OVERLAPPED form is implemented. */
typedef struct{uint64_t token;int fd;int writer;uint32_t access,share;int save_profile;int overlapped;int no_buffering;}SeFile64Entry;
/* Native cache policy is independent of the guest's sector/alignment policy.
 * Immutable readonly assets may use buffered pread when the filesystem lacks
 * direct I/O. This does not promise native page-cache bypass on that backend.
 * On Android, shared storage (/sdcard/Android/obb) runs over MediaProvider
 * FUSE backed by 4 KiB-sector UFS storage: open(O_DIRECT) succeeds on FUSE,
 * pread() fails with EINVAL on any 512-byte-aligned non-4 KiB offset/count
 * (e.g. Skyrim ReadFileEx SFX/BSA loads), and fcntl(F_SETFL, ~O_DIRECT) cannot
 * clear O_DIRECT on the FUSE daemon's lower fd (FUSE has no SETFL opcode).
 * Keep the 512-byte guest-sector contract in file_async64.h, using buffered
 * pread on Android. libc exposes O_DIRECT publicly with GNU feature selection;
 * glibc also supplies its underlying constant without it. */
static inline int se_file64_direct_flag(void){
#if defined(__ANDROID__)
 return 0;
#elif defined(O_DIRECT)
 return O_DIRECT;
#elif defined(__linux__) && defined(__O_DIRECT)
 return __O_DIRECT;
#else
 return 0;
#endif
}
static inline int se_file64_direct_unavailable(int error){
 return error==EINVAL||error==EOPNOTSUPP||error==ENOSYS;
}
typedef struct{const SeFolders64*folders;pthread_mutex_t gate;SeFile64Entry files[SE_FILE64_MAX];uint64_t sequence;unsigned count;const char*guest_cwd;int writable;int save_opens;}SeFile64;
static inline int se_file64_setup(SeFile64*s,const SeFolders64*folders){
 if(!s||!folders)return-1;memset(s,0,sizeof(*s));s->folders=folders;return pthread_mutex_init(&s->gate,NULL);
}
static inline void se_file64_destroy(SeFile64*s){
 for(unsigned i=0;i<s->count;++i)close(s->files[i].fd);pthread_mutex_destroy(&s->gate);memset(s,0,sizeof(*s));
}
static inline int se_file64_return(SeCpu*c,uint64_t value,uint32_t error){
 if(error)se_win_error(c,error);return c->error?c->error:se_crt_return(c,value);
}
static inline int se_file64_index(SeFile64*s,uint64_t token){for(unsigned i=0;i<s->count;++i)if(s->files[i].token==token)return(int)i;return-1;}
/* Opt-in save opens: synchronous ASCII regular files in the Saves subtree.
 * These entries share one process registry; external native mutation/sharing,
 * DELETE desired access, ACLs, reparse points and special flags remain stops.
 * All five dispositions with GENERIC_WRITE (optionally GENERIC_READ), and
 * OPEN_EXISTING/OPEN_ALWAYS with GENERIC_READ are supported. Share READ/WRITE/
 * DELETE bits are retained; actual deletion/rename of live entries still stops.
 * References: Microsoft CreateFileA and Creating and Opening Files tables. */
static inline int se_file64_save_name(const char*name){
 char normalized[260];size_t n=strnlen(name,260);if(n==260)return 0;
 for(size_t i=0;i<=n;++i)normalized[i]=name[i]=='/'?'\\':name[i];
 return se_save_path_is_saves64(normalized)||se_save_path_is_controlmap_custom64(normalized);
}
static inline int se_file64_save_open_joined(SeCpu*c,SeFile64*s,const char*name,uint64_t security,uint64_t template_file,
                                            uint32_t access,uint32_t share,uint32_t disposition,uint32_t flags){
 if(security||template_file||(flags&~0x48000080u)||(access&~0xc0000000u)||(share&~7u)||!access||disposition<1||disposition>5)return c->error=SE_TARGET;
 int writer=(access&0x40000000u)!=0;
 if(!writer&&disposition!=3&&disposition!=4)return c->error=SE_TARGET;
 char leaf[260];uint32_t error;const SeFolder64*mapping=NULL;
 int parent=se_folder_parent_path_map(c,s->folders,name,leaf,&error,&mapping);
 if(c->error)return c->error;if(parent<0)return se_file64_return(c,UINT64_MAX,error);
 if((writer||disposition!=3)&&!mapping->writable){close(parent);return se_file64_return(c,UINT64_MAX,5);}
 if(pthread_mutex_lock(&s->gate)){close(parent);return c->error=SE_TRAP;}
 struct stat before;int exists=!fstatat(parent,leaf,&before,AT_SYMLINK_NOFOLLOW);
 if(!exists&&errno!=ENOENT){int native=errno;pthread_mutex_unlock(&s->gate);close(parent);error=se_directory_error(native);return error?se_file64_return(c,UINT64_MAX,error):(c->error=SE_TARGET);}
 if(exists&&!S_ISREG(before.st_mode)){pthread_mutex_unlock(&s->gate);close(parent);return c->error=SE_TARGET;}
 if(exists&&disposition==1){pthread_mutex_unlock(&s->gate);close(parent);return se_file64_return(c,UINT64_MAX,80);}
 if(!exists&&(disposition==3||disposition==5)){pthread_mutex_unlock(&s->gate);close(parent);return se_file64_return(c,UINT64_MAX,2);}
 if(exists&&writer&&!(before.st_mode&0222)){pthread_mutex_unlock(&s->gate);close(parent);return se_file64_return(c,UINT64_MAX,5);}
 /* Check both directions before opening/truncating. No destructive failure on
  * sharing violation or registry exhaustion; serialize against other opens. */
 if(exists)for(unsigned i=0;i<s->count;++i){SeFile64Entry*e=&s->files[i];struct stat st;
  if(fstat(e->fd,&st)){pthread_mutex_unlock(&s->gate);close(parent);return c->error=SE_TARGET;}
  if(st.st_dev!=before.st_dev||st.st_ino!=before.st_ino)continue;
  if(!e->save_profile){pthread_mutex_unlock(&s->gate);close(parent);return c->error=SE_TARGET;}
  if(((access&0x80000000u)&&!(e->share&1))||((access&0x40000000u)&&!(e->share&2))||
     ((e->access&0x80000000u)&&!(share&1))||((e->access&0x40000000u)&&!(share&2))){
   pthread_mutex_unlock(&s->gate);close(parent);return se_file64_return(c,UINT64_MAX,32);}
 }
 if(s->count==SE_FILE64_MAX||s->sequence==UINT32_MAX){se_capacity_stop64(c,s->sequence==UINT32_MAX?"file_handles_tokens":"file_handles",s->sequence==UINT32_MAX?s->sequence:s->count,s->sequence==UINT32_MAX?UINT32_MAX:SE_FILE64_MAX,1);pthread_mutex_unlock(&s->gate);close(parent);return c->error;}
 int mode=(access==0xc0000000u)?O_RDWR:writer?O_WRONLY:O_RDONLY;
 int fd=openat(parent,leaf,mode|O_NOFOLLOW|O_CLOEXEC|(exists?0:O_CREAT|O_EXCL),0600);int native=errno;close(parent);
 if(fd<0){pthread_mutex_unlock(&s->gate);error=native==ENOENT?2:se_directory_error(native);return error?se_file64_return(c,UINT64_MAX,error):(c->error=SE_TARGET);}
 struct stat st;if(fstat(fd,&st)||!S_ISREG(st.st_mode)||(exists&&(st.st_dev!=before.st_dev||st.st_ino!=before.st_ino))){close(fd);pthread_mutex_unlock(&s->gate);return c->error=SE_TARGET;}
 if(exists&&(disposition==2||disposition==5)&&ftruncate(fd,0)){close(fd);pthread_mutex_unlock(&s->gate);return se_file64_return(c,UINT64_MAX,5);}
 uint64_t token=SE_FILE64_BASE+(++s->sequence);
 s->files[s->count++]=(SeFile64Entry){token,fd,writer,access,share,1,(flags&0x40000000u)!=0};pthread_mutex_unlock(&s->gate);
 /* CREATE_ALWAYS/OPEN_ALWAYS define LastError on success. Keep the established
  * zero-success profile for other dispositions, as used by the prefix. */
 se_win_error(c,exists&&(disposition==2||disposition==4)?183:0);
 return c->error?c->error:se_crt_return(c,token);
}
/* Shared open tail for the CreateFileA and CreateFileW profiles.  `name` is
 * the already read and (when a logical cwd is declared) joined ANSI path;
 * the save-path policy gate must run before this tail. */
static inline int se_file64_open_joined(SeCpu*c,SeFile64*s,const char*name,uint64_t security,uint64_t template_file,
                                        uint32_t access,uint32_t share,uint32_t disposition,uint32_t flags){
 if(s->save_opens&&s->writable&&se_file64_save_name(name))return se_file64_save_open_joined(c,s,name,security,template_file,access,share,disposition,flags);
 int writer=access==0x40000000u&&disposition==2&&s->writable;
 int no_buffering=(flags&0x20000000u)!=0,direct=no_buffering?se_file64_direct_flag():0;
 if((!writer&&(access!=0x80000000u||disposition!=3))||share!=1||security||template_file||(flags&~0x68000080u))return c->error=SE_TARGET;
 /* Scope new direct handles to existing readonly regular-file APC reads.
  * Synchronous/direct writes and save opens remain explicit stops. */
 if(no_buffering&&(writer||!(flags&0x40000000u)))return c->error=SE_TARGET;
 char leaf[260];uint32_t error;int parent=se_folder_parent_path(c,s->folders,name,leaf,&error);
 if(c->error){
  if(__atomic_load_n(&se_data_overlay64.armed,__ATOMIC_ACQUIRE)&&!writer&&access==0x80000000u&&disposition==3&&c->error==SE_TARGET&&!se_save_path_profile64(name)){
   c->error=0;return se_file64_return(c,UINT64_MAX,3);
  }
  return c->error;
 }
 if(parent<0)return se_file64_return(c,UINT64_MAX,error);
 if(pthread_mutex_lock(&s->gate)){close(parent);return c->error=SE_TRAP;}
 if(s->count==SE_FILE64_MAX||s->sequence==UINT32_MAX){se_capacity_stop64(c,s->sequence==UINT32_MAX?"file_handles_tokens":"file_handles",s->sequence==UINT32_MAX?s->sequence:s->count,s->sequence==UINT32_MAX?UINT32_MAX:SE_FILE64_MAX,1);pthread_mutex_unlock(&s->gate);close(parent);return c->error;}
 uint32_t existed=0;
 if(writer){ /* Validate the existing leaf before truncation: regular, not symlink, not already open. */
  struct stat before;if(!fstatat(parent,leaf,&before,AT_SYMLINK_NOFOLLOW)){if(!S_ISREG(before.st_mode)){pthread_mutex_unlock(&s->gate);close(parent);return c->error=SE_TARGET;}existed=1;
   for(unsigned i=0;i<s->count;++i){struct stat open_entry;if(!fstat(s->files[i].fd,&open_entry)&&open_entry.st_dev==before.st_dev&&open_entry.st_ino==before.st_ino){pthread_mutex_unlock(&s->gate);close(parent);return c->error=SE_TARGET;}}
   }
  else if(errno!=ENOENT){int failure=errno;pthread_mutex_unlock(&s->gate);close(parent);error=se_directory_error(failure);if(!error)return c->error=SE_TARGET;return se_file64_return(c,UINT64_MAX,error);}
 }
 int fd=openat(parent,leaf,writer?O_WRONLY|O_CREAT|O_TRUNC|O_NOFOLLOW|O_CLOEXEC:O_RDONLY|O_NOFOLLOW|O_CLOEXEC|direct,0600);
 /* Only a direct-I/O capability failure permits a retry. Keep the resolved
  * parent and O_NOFOLLOW/CLOEXEC policy; real access/I/O errors are not hidden. */
 if(fd<0&&direct&&se_file64_direct_unavailable(errno))fd=openat(parent,leaf,O_RDONLY|O_NOFOLLOW|O_CLOEXEC,0600);
 int failure=errno;close(parent);
 if(fd<0){pthread_mutex_unlock(&s->gate);error=failure==ENOENT?(writer?3:2):se_directory_error(failure);if(!error)return c->error=SE_TARGET;return se_file64_return(c,UINT64_MAX,error);}
 struct stat status;if(fstat(fd,&status)||!S_ISREG(status.st_mode)){pthread_mutex_unlock(&s->gate);close(fd);return se_file64_return(c,UINT64_MAX,5);}
 for(unsigned i=0;i<s->count;++i){struct stat open_entry;if((writer||s->files[i].writer)&&!fstat(s->files[i].fd,&open_entry)&&open_entry.st_dev==status.st_dev&&open_entry.st_ino==status.st_ino){pthread_mutex_unlock(&s->gate);close(fd);return c->error=SE_TARGET;}}
 uint64_t token=SE_FILE64_BASE+(++s->sequence);s->files[s->count++]=(SeFile64Entry){.token=token,.fd=fd,.writer=writer,.overlapped=(flags&0x40000000u)!=0,.no_buffering=no_buffering};pthread_mutex_unlock(&s->gate);
 /* Profile: zero LastError on successful open, except CREATE_ALWAYS over an existing file (ERROR_ALREADY_EXISTS). */
 se_win_error(c,existed?183:0);return c->error?c->error:se_crt_return(c,token);
}
static inline int se_create_file_a_import(SeCpu*c,SeFile64*s){
 uint64_t path=se_winarg(c,0),security=se_winarg(c,3),template_file=se_winarg(c,6);
 uint32_t access=(uint32_t)se_winarg(c,1),share=(uint32_t)se_winarg(c,2),disposition=(uint32_t)se_winarg(c,4),flags=(uint32_t)se_winarg(c,5);if(c->error)return c->error;
 if(!se_ptr(c,c->r[4],8,0))return c->error;
 char name[260];size_t n;for(n=0;n<sizeof name;++n){if(path+n<path)return c->error=SE_MEMORY;name[n]=(char)se_load(c,path+n,1);if(c->error)return c->error;if(!name[n])break;}
 if(!n||n==sizeof name){
  if(__atomic_load_n(&se_data_overlay64.armed,__ATOMIC_ACQUIRE)&&!(access&0x40000000u)&&access==0x80000000u&&disposition==3)return se_file64_return(c,UINT64_MAX,n?206:3);
  return c->error=SE_TARGET;
 }
 int writer=(access&0x40000000u)&&s->writable;
 if(s->guest_cwd&&!(n>=3&&name[1]==':'&&(name[2]=='\\'||name[2]=='/'))){ /* Opt-in: relative names join the declared logical cwd (GetFileAttributesEx rule). */
  const char*cwd=s->guest_cwd;size_t k=strnlen(cwd,260);
  if(k<3||k>=260||cwd[1]!=':'||cwd[2]!='\\'||cwd[k-1]=='\\'||name[0]=='\\'||name[0]=='/'||strchr(name,':')||n+1>=260-k){
   if(__atomic_load_n(&se_data_overlay64.armed,__ATOMIC_ACQUIRE)&&!writer&&access==0x80000000u&&disposition==3)return se_file64_return(c,UINT64_MAX,123);
   return c->error=SE_TARGET;
  }
  memmove(name+k+1,name,n+1);memcpy(name,cwd,k);name[k]='\\';
 }
 {char norm[260];size_t nn=strnlen(name,sizeof(norm)-1);for(size_t i=0;i<nn;++i)norm[i]=name[i]=='/'?'\\':name[i];norm[nn]=0;
  if(se_save_path_is_controlmap_game64(norm)&&se_folders_has_documents64(s->folders)){memcpy(name,SE_SAVE_CONTROLMAP_PROFILE_PATH64,sizeof(SE_SAVE_CONTROLMAP_PROFILE_PATH64));}}
 /* Save-path policy: paths inside the declared Skyrim profile must be inside the writable (writer) or readable (reader) scope. */
 if(se_save_scope_route64(c,name,writer?SE_SAVE_PATH_WRITE:SE_SAVE_PATH_READ))return c->error;
 return se_file64_open_joined(c,s,name,security,template_file,access,share,disposition,flags);
}
static inline int se_get_file_size_ex_import(SeCpu*c,SeFile64*s){
 uint64_t token=se_winarg(c,0),output=se_winarg(c,1);if(c->error)return c->error;
 if(pthread_mutex_lock(&s->gate))return c->error=SE_TRAP;int index=se_file64_index(s,token);
 if(index<0){pthread_mutex_unlock(&s->gate);return se_file64_return(c,0,6);}
 struct stat status;int result=fstat(s->files[index].fd,&status);pthread_mutex_unlock(&s->gate);
 if(result||status.st_size<0)return se_file64_return(c,0,5);
 se_store(c,output,(uint64_t)status.st_size,8);return c->error?c->error:se_crt_return(c,1);
}
/* Native signed-off_t profile. FILE_BEGIN uses unsigned distance; positions
 * beyond INT64_MAX stop explicitly. CURRENT/END use signed64 displacement.
 * Validate output before changing the shared native cursor. */
static inline int se_set_file_pointer_ex_import(SeCpu*c,SeFile64*s){
 uint64_t token=se_winarg(c,0),distance=se_winarg(c,1),output=se_winarg(c,2);uint32_t method=(uint32_t)se_winarg(c,3);if(c->error)return c->error;
 if(method>2)return se_file64_return(c,0,87);
 if(pthread_mutex_lock(&s->gate))return c->error=SE_TRAP;
 int index=se_file64_index(s,token);
 if(index<0){pthread_mutex_unlock(&s->gate);return se_file64_return(c,0,6);}
 if(output&&!se_ptr(c,output,8,1)){pthread_mutex_unlock(&s->gate);return c->error;}
 uint64_t base=0,target;int fd=s->files[index].fd;
 if(method==1){off_t current=lseek(fd,0,SEEK_CUR);if(current<0){pthread_mutex_unlock(&s->gate);return se_file64_return(c,0,5);}base=(uint64_t)current;}
 if(method==2){struct stat status;if(fstat(fd,&status)||status.st_size<0){pthread_mutex_unlock(&s->gate);return se_file64_return(c,0,5);}base=(uint64_t)status.st_size;}
 if(method&&distance>INT64_MAX){
  uint64_t magnitude=UINT64_C(0)-distance;
  if(magnitude>base){pthread_mutex_unlock(&s->gate);return se_file64_return(c,0,131);}
  target=base-magnitude;
 }else{
  if(distance>INT64_MAX||base>INT64_MAX-distance){pthread_mutex_unlock(&s->gate);return c->error=SE_TARGET;}
  target=base+distance;
 }
 off_t actual=lseek(fd,(off_t)target,SEEK_SET);pthread_mutex_unlock(&s->gate);
 if(actual<0)return se_file64_return(c,0,5);
 if(output)se_store(c,output,(uint64_t)actual,8);
 return c->error?c->error:se_file64_return(c,1,0);
}
/* Same POSIX time profile as GetFileAttributesExA: actual access/write times,
 * creation time0 because this backend does not expose filesystem birth time.
 * Every optional output is a full64 guest pointer to an8-byte FILETIME. */
static inline int se_get_file_time_import(SeCpu*c,SeFile64*s){
 uint64_t token=se_winarg(c,0),out[3]={se_winarg(c,1),se_winarg(c,2),se_winarg(c,3)};if(c->error)return c->error;
 if(pthread_mutex_lock(&s->gate))return c->error=SE_TRAP;
 int index=se_file64_index(s,token);struct stat status;int failed=index<0?0:fstat(s->files[index].fd,&status);
 pthread_mutex_unlock(&s->gate);
 if(index<0)return se_file64_return(c,0,6);
 if(failed)return se_file64_return(c,0,5);
 uint64_t times[3]={0};
 if(!se_filetime_posix(status.st_atim.tv_sec,status.st_atim.tv_nsec,&times[1])||!se_filetime_posix(status.st_mtim.tv_sec,status.st_mtim.tv_nsec,&times[2]))return c->error=SE_TARGET;
 for(unsigned i=0;i<3;++i)if(out[i]&&!se_ptr(c,out[i],8,1))return c->error;
 for(unsigned i=0;i<3;++i)if(out[i])se_store(c,out[i],times[i],8);
 return c->error?c->error:se_file64_return(c,1,0);
}
static inline int se_read_file_import(SeCpu*c,SeFile64*s){
 uint64_t token=se_winarg(c,0),buffer=se_winarg(c,1),count_output=se_winarg(c,3),overlapped=se_winarg(c,4);uint32_t count=(uint32_t)se_winarg(c,2);if(c->error)return c->error;
 if(!count_output||overlapped)return c->error=SE_TARGET;
 uint8_t*output=count?se_ptr(c,buffer,count,1):NULL;if(c->error)return c->error;
 if(!se_ptr(c,count_output,4,1)||!se_ptr(c,c->r[4],8,0))return c->error;
 if(pthread_mutex_lock(&s->gate))return c->error=SE_TRAP;int index=se_file64_index(s,token);
 if(index<0){pthread_mutex_unlock(&s->gate);se_store(c,count_output,0,4);return se_file64_return(c,0,6);}
 if(s->files[index].overlapped){pthread_mutex_unlock(&s->gate);return c->error=SE_TARGET;}
 se_store(c,count_output,0,4);
 if(s->files[index].save_profile&&!(s->files[index].access&0x80000000u)){pthread_mutex_unlock(&s->gate);return se_file64_return(c,0,5);}
 ssize_t n;do{n=read(s->files[index].fd,output,count);}while(n<0&&errno==EINTR);pthread_mutex_unlock(&s->gate);
 if(n<0)return se_file64_return(c,0,5);se_store(c,count_output,(uint32_t)n,4);if(!c->error)se_app_read_progress64((uint32_t)n);return c->error?c->error:se_crt_return(c,1);
}
static inline int se_write_file_import(SeCpu*c,SeFile64*s){
 uint64_t token=se_winarg(c,0),buffer=se_winarg(c,1),count_output=se_winarg(c,3),overlapped=se_winarg(c,4);uint32_t count=(uint32_t)se_winarg(c,2);if(c->error)return c->error;
 if(!count_output||overlapped)return c->error=SE_TARGET;
 const uint8_t*input=count?se_ptr(c,buffer,count,0):NULL;if(c->error)return c->error;
 if(!se_ptr(c,count_output,4,1)||!se_ptr(c,c->r[4],8,0))return c->error;
 if(pthread_mutex_lock(&s->gate))return c->error=SE_TRAP;int index=se_file64_index(s,token);
 if(index<0){pthread_mutex_unlock(&s->gate);se_store(c,count_output,0,4);return se_file64_return(c,0,6);}
 if(s->files[index].overlapped){pthread_mutex_unlock(&s->gate);return c->error=SE_TARGET;}
 se_store(c,count_output,0,4);
 if(!s->files[index].writer){pthread_mutex_unlock(&s->gate);return se_file64_return(c,0,5);}
 size_t done=0;while(done<count){ssize_t n=write(s->files[index].fd,input+done,count-done);if(n<0&&errno==EINTR)continue;if(n<=0)break;done+=(size_t)n;}
 pthread_mutex_unlock(&s->gate);se_store(c,count_output,(uint32_t)done,4);if(c->error)return c->error;
 if(done<count)return se_file64_return(c,0,errno==ENOSPC?112:5);
 return se_crt_return(c,1);
}
/* FlushFileBuffers: native fsync for writer handles; reader handles fail ERROR_ACCESS_DENIED like Win32. */
static inline int se_flush_file_buffers_import(SeCpu*c,SeFile64*s){
 uint64_t token=se_winarg(c,0);if(c->error)return c->error;
 if(pthread_mutex_lock(&s->gate))return c->error=SE_TRAP;int index=se_file64_index(s,token);
 if(index<0){pthread_mutex_unlock(&s->gate);return se_file64_return(c,0,6);}
 if(!s->files[index].writer){pthread_mutex_unlock(&s->gate);return se_file64_return(c,0,5);}
 int result;do{result=fsync(s->files[index].fd);}while(result&&errno==EINTR);pthread_mutex_unlock(&s->gate);
 return result?se_file64_return(c,0,5):se_crt_return(c,1);
}
static inline int se_file_close_handle_import(SeCpu*c,SeFile64*s){
 uint64_t token=se_winarg(c,0);if(c->error)return c->error;
 if(pthread_mutex_lock(&s->gate))return c->error=SE_TRAP;int index=se_file64_index(s,token);
 if(index<0){pthread_mutex_unlock(&s->gate);return se_file64_return(c,0,6);}
 int fd=s->files[index].fd;s->files[index]=s->files[--s->count];int result=close(fd);pthread_mutex_unlock(&s->gate);
 return se_file64_return(c,result?0:1,result?6:0);
}
#endif
