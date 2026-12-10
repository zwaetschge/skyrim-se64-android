/* Narrow CreateDirectoryA on explicitly configured native sandbox roots.
 * Exact-case ASCII path profile only; not general DOS/Unicode/ACL semantics.
 * Resolve each native parent with O_NOFOLLOW; no guest path reaches host root.
 */
#ifndef SE64_DIRECTORY64_H
#define SE64_DIRECTORY64_H
#include "folders64.h"
#include "win64.h"
#include "save_scope64.h"
#include <fcntl.h>
#include <unistd.h>
#include <errno.h>
#include <dirent.h>
#include "se64_perf_ctl64.h"
static inline uint32_t se_directory_error(int error){
 switch(error){case EEXIST:return 183;case ENOENT:case ENOTDIR:return 3;case EACCES:case EPERM:case EROFS:return 5;case ENAMETOOLONG:return 206;default:return 0;}
}
static inline int se_folder_ascii_equal(const char*a,const char*b){
 for(;;++a,++b){unsigned x=(unsigned char)*a,y=(unsigned char)*b;if(x>='A'&&x<='Z')x+=32;if(y>='A'&&y<='Z')y+=32;if(x!=y)return 0;if(!x)return 1;}
}
static inline int se_folder_ascii_n_equal(const char*a,const char*b,size_t count){
 for(size_t i=0;i<count;++i){unsigned x=(unsigned char)a[i],y=(unsigned char)b[i];if(x>='A'&&x<='Z')x+=32;if(y>='A'&&y<='Z')y+=32;if(x!=y)return 0;}return 1;
}
static inline int se_folders_has_documents64(const SeFolders64*state){
 if(!state||!state->folders||state->count>8)return 0;
 for(size_t i=0;i<state->count;++i){const char*gp=state->folders[i].guest_path;if(gp&&se_folder_ascii_equal(gp,"Z:\\SE64\\Documents"))return 1;}
 return 0;
}
static inline int se_folder_component(SeCpu*c,const SeFolders64*state,int parent,const char*name,char actual[260],uint32_t*error){
 size_t length=strnlen(name,260);if(length==260)return c->error=SE_TARGET,0;
 memcpy(actual,name,length+1);if(!(state->flags&SE_FOLDER_ASCII_CASEFOLD))return 1;
 /* A fresh open-file description keeps directory offsets independent across
  * repeated lookups; dup(parent) would share the readdir offset. */
 int fd=openat(parent,".",O_RDONLY|O_DIRECTORY|O_CLOEXEC|O_NOFOLLOW);
 if(fd<0){*error=se_directory_error(errno);if(!*error)c->error=SE_TARGET;return 0;}
 DIR*directory=fdopendir(fd);if(!directory){close(fd);return c->error=SE_TARGET,0;}
 unsigned matches=0;struct dirent*entry;errno=0;
 while((entry=readdir(directory))){
  if(!se_folder_ascii_equal(entry->d_name,name))continue;
  if(++matches>1){closedir(directory);return c->error=SE_TARGET,0;}
  size_t n=strlen(entry->d_name);if(n>=260){closedir(directory);return c->error=SE_TARGET,0;}
  memcpy(actual,entry->d_name,n+1);
 }
 int failure=errno;closedir(directory);if(failure){*error=se_directory_error(failure);if(!*error)c->error=SE_TARGET;return 0;}
 return 1; /* Missing name stays unchanged for the real native error/result. */
}
/* Opt-in Data mods overlay (default OFF: se_data_overlay64.armed==0 leaves every
 * resolution byte-for-byte unchanged). When armed, a guest path that resolves
 * through the read-only game mapping (native directory == .game) and lies
 * strictly below its "Data" component is first looked up under .dir (the mods
 * tree mirroring Data): if every parent exists there as a real directory and
 * the leaf exists as a regular file or directory, that overlay parent/leaf is
 * returned; otherwise resolution falls through to the original data. Same
 * ASCII casefold/O_NOFOLLOW policy; the original data is never modified.
 * FindFirstFileA merges both directories (find_file64.h). The thread-local
 * record below lets find_file64 learn the Data-relative directory. */
typedef struct{int armed;char game[256];char dir[512];}SeDataOverlay64;
static SeDataOverlay64 se_data_overlay64;
typedef struct{int bypass,eligible;char rel[260];}SeDataOverlaySeen64;
static _Thread_local SeDataOverlaySeen64 se_data_overlay64_seen;
/* nt85: Read-only Negative VFS Lookup Cache for Mods/ overlay (eliminates repeated
 * ENOENT opendir/readdir/fstatat syscalls on 233+ mod loads). 16384 slots x 16B = 256 KiB,
 * dual 64-bit hashes (FNV-1a + DJB2/Mix) over ASCII-lowercased Data-relative path.
 * Strictly read-only (only armed non-writable Data overlay); cleared on se_mods_overlay64_arm().
 * Opt-out via SE64_VFS_NEG_CACHE=0. */
#define SE_VFS_NEG_SLOTS 16384u
typedef struct{uint64_t h1,h2;}SeVfsNegSlot64;
static SeVfsNegSlot64 se_vfs_neg_cache64[SE_VFS_NEG_SLOTS];
static volatile int se_vfs_neg_lock64;
static int se_vfs_neg_enabled64_flag = -1;
static inline int se_vfs_neg_enabled64(void){
 int v=__atomic_load_n(&se_vfs_neg_enabled64_flag,__ATOMIC_RELAXED);
 if(__builtin_expect(v>=0,1))return v;
 const char*e=getenv("SE64_VFS_NEG_CACHE");
 v=(e&&e[0]=='0'&&e[1]==0)?0:1;
 __atomic_store_n(&se_vfs_neg_enabled64_flag,v,__ATOMIC_RELAXED);
 return v;
}
static inline void se_vfs_neg_clear64(void){
 while(__atomic_exchange_n(&se_vfs_neg_lock64,1,__ATOMIC_ACQUIRE)){}
 memset(se_vfs_neg_cache64,0,sizeof se_vfs_neg_cache64);
 __atomic_store_n(&se_vfs_neg_lock64,0,__ATOMIC_RELEASE);
}
static inline void se_vfs_neg_hash64(const char*rel,uint64_t*out1,uint64_t*out2){
 uint64_t h1=UINT64_C(14695981039346656037),h2=UINT64_C(5381);
 size_t len=0;
 for(const unsigned char*p=(const unsigned char*)rel;*p;++p,++len){
  unsigned ch=*p;if(ch>='A'&&ch<='Z')ch+=32;if(ch=='/')ch='\\';
  h1^=(uint64_t)ch;h1*=UINT64_C(1099511628211);
  h2=((h2<<5)+h2)^(uint64_t)ch;
 }
 h2^=(uint64_t)len*UINT64_C(0x9e3779b97f4a7c15);
 h2^=h2>>30;h2*=UINT64_C(0xbf58476d1ce4e5b9);h2^=h2>>27;
 if(!h1)h1=1;
 *out1=h1;*out2=h2;
}
static inline int se_vfs_neg_lookup64(uint64_t h1,uint64_t h2){
 uint32_t base=(uint32_t)(h1&(SE_VFS_NEG_SLOTS-1u))&~1u;
 int hit=0;
 while(__atomic_exchange_n(&se_vfs_neg_lock64,1,__ATOMIC_ACQUIRE)){}
 if((se_vfs_neg_cache64[base].h1==h1&&se_vfs_neg_cache64[base].h2==h2)||
    (se_vfs_neg_cache64[base+1].h1==h1&&se_vfs_neg_cache64[base+1].h2==h2))hit=1;
 __atomic_store_n(&se_vfs_neg_lock64,0,__ATOMIC_RELEASE);
 return hit;
}
static inline void se_vfs_neg_insert64(uint64_t h1,uint64_t h2){
 uint32_t base=(uint32_t)(h1&(SE_VFS_NEG_SLOTS-1u))&~1u;
 int stored=0;
 while(__atomic_exchange_n(&se_vfs_neg_lock64,1,__ATOMIC_ACQUIRE)){}
 if(se_vfs_neg_cache64[base].h1==0||se_vfs_neg_cache64[base].h1==h1){
  if(se_vfs_neg_cache64[base].h1!=h1||se_vfs_neg_cache64[base].h2!=h2)stored=1;
  se_vfs_neg_cache64[base].h1=h1;se_vfs_neg_cache64[base].h2=h2;
 }else if(se_vfs_neg_cache64[base+1].h1==0||se_vfs_neg_cache64[base+1].h1==h1){
  if(se_vfs_neg_cache64[base+1].h1!=h1||se_vfs_neg_cache64[base+1].h2!=h2)stored=1;
  se_vfs_neg_cache64[base+1].h1=h1;se_vfs_neg_cache64[base+1].h2=h2;
 }else{
  /* 2-way replace using secondary hash parity */
  uint32_t way=(uint32_t)(h2&1u);
  se_vfs_neg_cache64[base+way].h1=h1;se_vfs_neg_cache64[base+way].h2=h2;stored=1;
 }
 __atomic_store_n(&se_vfs_neg_lock64,0,__ATOMIC_RELEASE);
 if(stored)se64_perf_ctl_inc_vfs_store();
}
/* rel: Data-relative path ("" = Data itself), '\\'-separated. Returns an
 * O_DIRECTORY fd of the overlay counterpart directory or -1 (absent/any error). */
static inline int se_data_overlay64_open_dir(SeCpu*c,const SeFolders64*state,const char*rel){
 int fd=open(se_data_overlay64.dir,O_RDONLY|O_DIRECTORY|O_CLOEXEC);if(fd<0)return -1;
 char buf[260];size_t n=strnlen(rel,259);memcpy(buf,rel,n);buf[n]=0;
 for(char*p=buf;*p;){char*end=strchr(p,'\\');if(end)*end=0;char actual[260];uint32_t error=0;
  SeCpu probe=*c;probe.error=0;if(!se_folder_component(&probe,state,fd,p,actual,&error)||probe.error){close(fd);return -1;}
  int next=openat(fd,actual,O_RDONLY|O_DIRECTORY|O_CLOEXEC|O_NOFOLLOW);close(fd);if(next<0)return -1;fd=next;if(!end)break;p=end+1;}
 return fd;
}
/* path+start..n: mapping-relative components (validated). Returns overlay parent fd + leaf, or -1. */
static inline int se_data_overlay64_resolve(SeCpu*c,const SeFolders64*state,const SeFolder64*mapping,const char*rest,char leaf[260]){
 if(!__atomic_load_n(&se_data_overlay64.armed,__ATOMIC_ACQUIRE)||mapping->writable||strcmp(mapping->native_directory,se_data_overlay64.game))return -1;
 if(!se_folder_ascii_n_equal(rest,"Data",4)||(rest[4]&&rest[4]!='\\'))return -1;
 const char*rel=rest[4]?rest+5:"";
 if(se_data_overlay64_seen.bypass){se_data_overlay64_seen.eligible=1;size_t k=strnlen(rel,259);memcpy(se_data_overlay64_seen.rel,rel,k);se_data_overlay64_seen.rel[k]=0;return -1;}
 if(!*rel)return -1; /* Data itself always resolves to the original directory */
 int use_neg=se_vfs_neg_enabled64();uint64_t nh1=0,nh2=0;
 if(use_neg){se_vfs_neg_hash64(rel,&nh1,&nh2);if(se_vfs_neg_lookup64(nh1,nh2)){se64_perf_ctl_inc_vfs_hit();return -1;}}
 char dir[260];size_t k=strnlen(rel,259);memcpy(dir,rel,k);dir[k]=0;char*cut=strrchr(dir,'\\');const char*name=cut?cut+1:dir;
 char name_copy[260];memcpy(name_copy,name,strlen(name)+1);if(cut)*cut=0;else dir[0]=0;
 int fd=se_data_overlay64_open_dir(c,state,dir);if(fd<0){if(use_neg)se_vfs_neg_insert64(nh1,nh2);return -1;}
 char actual[260];uint32_t error=0;SeCpu probe=*c;probe.error=0;if(!se_folder_component(&probe,state,fd,name_copy,actual,&error)||probe.error){close(fd);if(use_neg)se_vfs_neg_insert64(nh1,nh2);return -1;}
 struct stat st;if(fstatat(fd,actual,&st,AT_SYMLINK_NOFOLLOW)||!(S_ISREG(st.st_mode)||S_ISDIR(st.st_mode))){close(fd);if(use_neg)se_vfs_neg_insert64(nh1,nh2);return -1;}
 memcpy(leaf,actual,strlen(actual)+1);return fd;
}
/* Native parent descriptor, basename and a modeled Win32 error on native
 * failures. Unsupported namespaces/aliases/symlinks remain explicit stops.
 * round21:se64-glm-files3 variant that also reports which mapping matched
 * (prefix resolution otherwise identical); pass NULL to ignore. */
static inline int se_folder_parent_path_map(SeCpu*c,const SeFolders64*state,const char*name,char leaf[260],uint32_t*error,const SeFolder64**matched){
 char path[260];size_t n=name?strnlen(name,sizeof(path)):sizeof(path);*error=0;
 if(!state||!state->folders||state->count>8||(state->flags&~(SE_FOLDER_ASCII_CASEFOLD|SE_FOLDER_LONGEST_PREFIX)))return c->error=SE_TARGET,-1;
 if(n==sizeof(path))return c->error=SE_TARGET,-1;
 memcpy(path,name,n+1);
 for(size_t i=0;i<n;++i)if(path[i]=='/')path[i]='\\'; /* Win32 ANSI accepts either separator. */
 while(n>3&&path[n-1]=='\\')path[--n]=0; /* Original CreateDirectory paths carry trailing separators. */
 const SeFolder64*mapping=NULL;size_t prefix=0;
 for(size_t i=0;i<state->count;++i){const SeFolder64*m=state->folders+i;if(!m->guest_path||!m->native_directory)continue;size_t k=strnlen(m->guest_path,260);if(k<=n&&((state->flags&SE_FOLDER_ASCII_CASEFOLD)?se_folder_ascii_n_equal(path,m->guest_path,k):!memcmp(path,m->guest_path,k))&&(path[k]==0||path[k]=='\\')){if(mapping){if(!(state->flags&SE_FOLDER_LONGEST_PREFIX)||k==prefix)return c->error=SE_TARGET,-1;if(k<prefix)continue;}mapping=m;prefix=k;}}
 if(!mapping)return c->error=SE_TARGET,-1;
 if(matched)*matched=mapping;
 size_t start=prefix;if(path[start]=='\\')++start;
 if(path[prefix]&&!path[start])return c->error=SE_TARGET,-1;
 int overlay_data=__atomic_load_n(&se_data_overlay64.armed,__ATOMIC_ACQUIRE)&&!mapping->writable&&!strcmp(mapping->native_directory,se_data_overlay64.game)&&start<n&&se_folder_ascii_n_equal(path+start,"Data\\",5);
 for(size_t i=start;i<n;++i){unsigned ch=(unsigned char)path[i];if(ch<32||ch>126||ch=='/'||ch==':'||ch=='*'||ch=='?'||ch=='"'||ch=='<'||ch=='>'||ch=='|'){if(overlay_data){*error=123;return -1;}return c->error=SE_TARGET,-1;}}
 /* Validate all components before performing any native operation. */
 for(size_t i=start;i<n;){size_t end=i;while(end<n&&path[end]!='\\')++end;size_t length=end-i;if(length==2&&path[i]=='.'&&path[i+1]=='.')return c->error=SE_TARGET,-1;if(!length||(length==1&&path[i]=='.')||path[end-1]=='.'||path[end-1]==' '){if(overlay_data){*error=123;return -1;}return c->error=SE_TARGET,-1;}i=end+1;}
 if(__builtin_expect(__atomic_load_n(&se_data_overlay64.armed,__ATOMIC_ACQUIRE),0)&&start<n){int ofd=se_data_overlay64_resolve(c,state,mapping,path+start,leaf);if(ofd>=0)return ofd;}
 int fd=open(mapping->native_directory,O_RDONLY|O_DIRECTORY|O_CLOEXEC|O_NOFOLLOW);
 if(fd<0){*error=se_directory_error(errno);if(!*error)c->error=SE_TARGET;return -1;}
 if(start==n){memcpy(leaf,".",2);return fd;}
 for(size_t i=start;;){
  char*end=strchr(path+i,'\\');if(end)*end=0;
  char actual[260];if(!se_folder_component(c,state,fd,path+i,actual,error)){close(fd);return -1;}
  if(!end){memcpy(leaf,actual,strlen(actual)+1);return fd;}
  int next=openat(fd,actual,O_RDONLY|O_DIRECTORY|O_CLOEXEC|O_NOFOLLOW);int native_error=errno;struct stat entry;int symlink=next<0&&!fstatat(fd,actual,&entry,AT_SYMLINK_NOFOLLOW)&&S_ISLNK(entry.st_mode);close(fd);if(symlink)return c->error=SE_TARGET,-1;if(next<0){*error=se_directory_error(native_error);if(!*error)c->error=SE_TARGET;return -1;}fd=next;i=(size_t)(end-path)+1;
 }
}
static inline int se_folder_parent_path(SeCpu*c,const SeFolders64*state,const char*name,char leaf[260],uint32_t*error){return se_folder_parent_path_map(c,state,name,leaf,error,NULL);}
static inline int se_folder_parent(SeCpu*c,const SeFolders64*state,uint64_t guest,char leaf[260],uint32_t*error){
 char path[260];*error=0;
 for(size_t n=0;n<sizeof(path);++n){uint64_t a=guest+n;if(a<guest)return c->error=SE_MEMORY,-1;path[n]=(char)se_load(c,a,1);if(c->error)return -1;if(!path[n])return se_folder_parent_path(c,state,path,leaf,error);}
 return c->error=SE_TARGET,-1;
}
static inline int se_create_directory_a_finish(SeCpu*c,const SeFolders64*state,int fd,char leaf[260],uint32_t error);
static inline int se_create_directory_a_import(SeCpu*c,const SeFolders64*state){
 uint64_t path=se_winarg(c,0),security=se_winarg(c,1);if(c->error)return c->error;
 if(security)return c->error=SE_TARGET;
 char leaf[260];uint32_t error;int fd=se_folder_parent(c,state,path,leaf,&error);
 return se_create_directory_a_finish(c,state,fd,leaf,error);
}
/* Read the CreateDirectoryA name argument and join relative names to the
 * declared logical cwd (round21:se64-vb-createdira shared by the cwd and save
 * variants; the joined path lands in `use`, semantics identical to the former
 * in-place join of se_create_directory_a_cwd_import). */
static inline int se_directory_name64(SeCpu*c,const char*cwd,char use[260]){
 uint64_t path=se_winarg(c,0);if(c->error)return c->error;
 size_t n=0;for(;;++n){if(n==260)return c->error=SE_TARGET;uint64_t a=path+n;if(a<path)return c->error=SE_MEMORY;use[n]=(char)se_load(c,a,1);if(c->error)return c->error;if(!use[n])break;}
 int relative=n&&use[0]!='\\'&&use[0]!='/'&&!(n>1&&use[1]==':');
 if(cwd&&relative){char joined[260];size_t k=strnlen(cwd,260);if(!k||k+1+n>=sizeof(joined))return c->error=SE_TARGET;memcpy(joined,cwd,k);joined[k]='\\';memcpy(joined+k+1,use,n+1);memcpy(use,joined,sizeof(joined));}
 return 0;
}
/* Optional declared logical cwd: names without drive or leading separator are
 * joined to it first (Win32 relative CreateDirectoryA); other names unchanged. */
static inline int se_create_directory_a_cwd_import(SeCpu*c,const SeFolders64*state,const char*cwd){
 uint64_t security=se_winarg(c,1);if(c->error)return c->error;
 if(security)return c->error=SE_TARGET;
 char use[260];if(se_directory_name64(c,cwd,use))return c->error;
 char leaf[260];uint32_t error;int fd=se_folder_parent_path(c,state,use,leaf,&error);
 return se_create_directory_a_finish(c,state,fd,leaf,error);
}
/* round21:se64-vb-createdira save-profile CreateDirectoryA: the same declared-cwd join and
 * native mkdir as the cwd variant, plus the route-facing save gate. Inside the declared
 * Skyrim profile only the exact Saves directory may be created (SE_SAVE_PATH_CREATE_DIR);
 * paths outside the profile pass through unchanged to the mapped mkdir. The gate runs
 * before any native operation, so a denial leaves all guest state unchanged. */
static inline int se_create_directory_a_save_import(SeCpu*c,const SeFolders64*state,const char*cwd){
 uint64_t security=se_winarg(c,1);if(c->error)return c->error;
 if(security)return c->error=SE_TARGET;
 char use[260];if(se_directory_name64(c,cwd,use))return c->error;
 if(se_save_scope_route64(c,use,SE_SAVE_PATH_CREATE_DIR))return c->error;
 char leaf[260];uint32_t error;int fd=se_folder_parent_path(c,state,use,leaf,&error);
 return se_create_directory_a_finish(c,state,fd,leaf,error);
}
static inline int se_create_directory_a_finish(SeCpu*c,const SeFolders64*state,int fd,char leaf[260],uint32_t error){
 (void)state;if(c->error){if(fd>=0)close(fd);return c->error;}
 if(fd<0){se_win_error(c,error);return c->error?c->error:se_crt_return(c,0);}
 int result=mkdirat(fd,leaf,0700);int native_error=errno;close(fd);
 if(!result)return se_crt_return(c,1);
 error=se_directory_error(native_error);if(!error)return c->error=SE_TARGET;
 se_win_error(c,error);return c->error?c->error:se_crt_return(c,0);
}
#endif
