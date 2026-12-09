/* SaveLoadManager path gate.  This is deliberately narrower than the general
 * per-run Documents/LocalAppData writer.  A caller applies it before dispatch
 * to the existing file, mutation, FindFirstFile and CreateDirectory imports.
 * The declared writable set is the Skyrim Saves subtree plus Skyrim.ini and
 * SkyrimPrefs.ini in the game's Documents profile. */
#ifndef SE64_SAVE_SCOPE64_H
#define SE64_SAVE_SCOPE64_H
#include "abi.h"

enum { SE_SAVE_SCOPE_PATH_MAX=260 };
typedef enum {
 SE_SAVE_PATH_WRITE=1,       /* CreateFile CREATE_ALWAYS, WriteFile, metadata */
 SE_SAVE_PATH_MUTATE=2,      /* DeleteFile, rename/MoveFile */
 SE_SAVE_PATH_FIND_ESS=3,    /* FindFirstFileA, exact Saves\\*.ess pattern */
 SE_SAVE_PATH_CREATE_DIR=4,  /* CreateDirectoryA, exact Saves directory */
 SE_SAVE_PATH_READ=5         /* read-only probes: reader opens, GetFileAttributes, _access */
} SeSavePathOperation64;

static inline unsigned char se_save_ascii_lower(unsigned char c){return c>='A'&&c<='Z'?(unsigned char)(c+('a'-'A')):c;}
static inline int se_save_ascii_equal(const char*a,const char*b){
 while(*a&&*b){if(se_save_ascii_lower((unsigned char)*a)!=se_save_ascii_lower((unsigned char)*b))return 0;++a;++b;}return *a==*b;
}
/* Decode one bounded ANSI path. Relative paths join the explicitly declared
 * game cwd. Only slash normalization is performed; dot components, UNC,
 * alternate drives, device names, and non-ASCII paths are outside this gate. */
static inline int se_save_path_read64(SeCpu*c,uint64_t guest,const char*cwd,char out[SE_SAVE_SCOPE_PATH_MAX]){
 size_t n=0;for(;n<SE_SAVE_SCOPE_PATH_MAX;++n){if(guest+n<guest)return c->error=SE_MEMORY,0;out[n]=(char)se_load(c,guest+n,1);if(c->error)return 0;if(!out[n])break;}
 if(!n||n==SE_SAVE_SCOPE_PATH_MAX)return c->error=SE_TARGET,0;
 for(size_t i=0;i<n;++i){if((unsigned char)out[i]<32||(unsigned char)out[i]>126)return c->error=SE_TARGET,0;if(out[i]=='/')out[i]='\\';}
 if(!(n>=3&&out[1]==':'&&out[2]=='\\')){
  size_t k=cwd?strnlen(cwd,SE_SAVE_SCOPE_PATH_MAX):SE_SAVE_SCOPE_PATH_MAX;
  if(k<3||k>=SE_SAVE_SCOPE_PATH_MAX||cwd[1]!=':'||cwd[2]!='\\'||cwd[k-1]=='\\'||out[0]=='\\'||strchr(out,':')||n+1>=SE_SAVE_SCOPE_PATH_MAX-k)return c->error=SE_TARGET,0;
  memmove(out+k+1,out,n+1);memcpy(out,cwd,k);out[k]='\\';n+=k+1;
 }
 /* Reject dot components instead of relying on the lower-level path mapper. */
 for(size_t i=3;i<n;){size_t j=i;while(j<n&&out[j]!='\\')++j;size_t len=j-i;
  if((len==1&&out[i]=='.')||(len==2&&out[i]=='.'&&out[i+1]=='.'))return c->error=SE_TARGET,0;
  i=j+1;
 }
 /* Fold repeated separators but keep the drive root intact. */
 size_t w=3;for(size_t i=3;i<=n;++i){if(out[i]=='\\'&&out[w-1]=='\\')continue;out[w++]=out[i];}out[w-1]=0;
 return 1;
}
/* Profile directory prefix length when the joined path is under the declared
 * Skyrim profile directory, else 0.  The profile root is the game's
 * Documents\My Games\Skyrim Special Edition directory, with or without the
 * GOG build's " GOG" directory suffix; the prefix compare is preceded by a
 * bounded length check so short paths never read past the input. */
static inline size_t se_save_path_profile64(const char*p){
 static const char root[]="Z:\\SE64\\Documents\\My Games\\Skyrim Special Edition";
 size_t n=sizeof(root)-1;
 if(strnlen(p,SE_SAVE_SCOPE_PATH_MAX)<n)return 0;
 for(size_t i=0;i<n;++i)if(se_save_ascii_lower((unsigned char)p[i])!=se_save_ascii_lower((unsigned char)root[i]))return 0;
 if(p[n]==' '){ /* optional GOG-build directory suffix " GOG" inside the same component */
  static const char gog[]="GOG";size_t i=0;
  while(i<sizeof(gog)-1&&p[n+1+i]&&se_save_ascii_lower((unsigned char)p[n+1+i])==se_save_ascii_lower((unsigned char)gog[i]))++i;
  if(i==sizeof(gog)-1&&(p[n+4]==0||p[n+4]=='\\'))n+=4;
 }
 if(p[n]!=0&&p[n]!='\\')return 0;
 return n;
}
static inline int se_save_path_is_saves64(const char*p){
 size_t n=se_save_path_profile64(p);if(!n||p[n]!='\\')return 0;
 static const char saves[]="Saves";size_t k=sizeof(saves)-1;
 for(size_t i=0;i<k;++i)if(se_save_ascii_lower((unsigned char)p[n+1+i])!=se_save_ascii_lower((unsigned char)saves[i]))return 0;
 return p[n+1+k]==0||p[n+1+k]=='\\';
}
static inline int se_save_path_is_ini64(const char*p){
 size_t n=se_save_path_profile64(p);if(!n||p[n]!='\\')return 0;
 const char*leaf=p+n+1;return se_save_ascii_equal(leaf,"Skyrim.ini")||se_save_ascii_equal(leaf,"SkyrimPrefs.ini");
}
/* Skyrim's built-in Settings -> Controls saves/reads remapped bindings in
 * ControlMap_Custom.txt relative to the game folder (Z:\SE64\Game\). Route it
 * cleanly into the writable persistent profile directory. */
#define SE_SAVE_CONTROLMAP_PROFILE_PATH64 "Z:\\SE64\\Documents\\My Games\\Skyrim Special Edition GOG\\ControlMap_Custom.txt"
static inline int se_save_path_is_controlmap_game64(const char*p){
 return se_save_ascii_equal(p,"ControlMap_Custom.txt")
     || se_save_ascii_equal(p,".\\ControlMap_Custom.txt")
     || se_save_ascii_equal(p,"Z:\\SE64\\Game\\ControlMap_Custom.txt");
}
static inline int se_save_path_is_controlmap_custom64(const char*p){
 if(se_save_path_is_controlmap_game64(p))return 1;
 size_t n=se_save_path_profile64(p);if(!n||p[n]!='\\')return 0;
 return se_save_ascii_equal(p+n+1,"ControlMap_Custom.txt");
}
/* Policy decision on one joined, normalized path. 0 when allowed; on denial
 * c->error is SE_TARGET and the caller must not dispatch. */
static inline int se_save_scope_joined64(SeCpu*c,const char*path,SeSavePathOperation64 op){
 switch(op){
 case SE_SAVE_PATH_WRITE:case SE_SAVE_PATH_MUTATE:return se_save_path_is_saves64(path)||se_save_path_is_ini64(path)||se_save_path_is_controlmap_custom64(path)?0:(c->error=SE_TARGET);
 case SE_SAVE_PATH_FIND_ESS:{
  size_t n=se_save_path_profile64(path);if(!n||path[n]!='\\')return c->error=SE_TARGET;
  return se_save_ascii_equal(path+n+1,"Saves\\*.ess")?0:(c->error=SE_TARGET);
 }
 case SE_SAVE_PATH_CREATE_DIR:{
  size_t n=se_save_path_profile64(path);if(!n)return c->error=SE_TARGET;
  if(!path[n]||(path[n]=='\\'&&!path[n+1]))return 0;       /* the profile directory itself (the game creates it first) */
  if(path[n]!='\\')return c->error=SE_TARGET;
  const char*rest=path+n+1;size_t k=strnlen(rest,SE_SAVE_SCOPE_PATH_MAX);
  if(k==6&&rest[5]=='\\'){char t[6];memcpy(t,rest,5);t[5]=0;return se_save_ascii_equal(t,"Saves")?0:(c->error=SE_TARGET);}
  return se_save_ascii_equal(rest,"Saves")?0:(c->error=SE_TARGET);
 }
 case SE_SAVE_PATH_READ:{
  size_t n=se_save_path_profile64(path);if(!n)return 0;
  if(!path[n])return 0;                                   /* the profile directory itself */
  if(path[n]!='\\')return c->error=SE_TARGET;
  if(se_save_path_is_saves64(path))return 0;               /* the Saves subtree */
  return strchr(path+n+1,'\\')? (int)(c->error=SE_TARGET):0; /* direct children (the ini/custom files); deeper out-of-scope stops */
 }
 default:return c->error=SE_TARGET;
 }
}
static inline int se_save_scope_path64(SeCpu*c,uint64_t guest,const char*cwd,SeSavePathOperation64 op){
 char path[SE_SAVE_SCOPE_PATH_MAX];if(!se_save_path_read64(c,guest,cwd,path))return c->error?c->error:SE_TARGET;
 return se_save_scope_joined64(c,path,op);
}
/* Route-facing scoped gate for import adapters.  `joined` is the path as the
 * route itself reads/joins it (byte-wise, any case, either separator); only
 * slash normalization is added here.  Paths outside the declared Skyrim
 * profile directory pass through unchanged (0) and keep flowing to the broad
 * provider; paths inside the profile must satisfy the operation policy. */
static inline int se_save_scope_route64(SeCpu*c,const char*joined,SeSavePathOperation64 op){
 char path[SE_SAVE_SCOPE_PATH_MAX];size_t n=0;
 while(joined[n]&&n<SE_SAVE_SCOPE_PATH_MAX){path[n]=joined[n]=='/'?'\\':joined[n];++n;}
 if(n==SE_SAVE_SCOPE_PATH_MAX)return c->error=SE_TARGET;
 path[n]=0;
 if(!se_save_path_profile64(path))return 0;
 return se_save_scope_joined64(c,path,op);
}
/* Convenience for import adapters. Returns 0 when allowed; on denial/error it
 * has already set c->error and callers must not dispatch the broad provider. */
static inline int se_save_scope_arg64(SeCpu*c,unsigned argument,const char*cwd,SeSavePathOperation64 op){
 uint64_t guest=se_winarg(c,argument);if(c->error)return c->error;if(!guest)return c->error=SE_TARGET;return se_save_scope_path64(c,guest,cwd,op);
}
#endif
