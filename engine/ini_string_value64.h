/* Native ordinary ASCII INI strings under declared roots. No registry
 * IniFileMapping, enumeration, BOM/Unicode or writes. Full64 pointers;
 * capacity is DWORD. Original Windows profile DLL is not executed here.
 */
#ifndef SE64_INI_STRING_VALUE64_H
#define SE64_INI_STRING_VALUE64_H
#include "ini_missing_int64.h"
static inline int se_ini_lookup_ascii_n64(const uint8_t*data,size_t size,const char*section,const char*key,uint8_t*value,size_t capacity,int truncate,size_t*length){
 int selected=0;for(size_t i=0;i<size;++i)if(!data[i]||data[i]>127)return -1;
 for(size_t start=0;start<size;){size_t end=start;while(end<size&&data[end]!='\n')++end;size_t a=start,b=end;while(a<b&&(data[a]==' '||data[a]=='\t'||data[a]=='\r'))++a;while(b>a&&(data[b-1]==' '||data[b-1]=='\t'||data[b-1]=='\r'))--b;
  if(a<b&&data[a]!=';'){
   if(data[a]=='['){size_t close=a+1;while(close<b&&data[close]!=']')++close;selected=close<b&&se_ini_equal(data+a+1,close-a-1,section);}
   else if(selected){size_t equals=a;while(equals<b&&data[equals]!='=')++equals;if(equals<b){size_t last=equals;while(last>a&&(data[last-1]==' '||data[last-1]=='\t'))--last;
    if(se_ini_equal(data+a,last-a,key)){a=equals+1;while(a<b&&(data[a]==' '||data[a]=='\t'))++a;if(b-a>=2&&(data[a]=='\''||data[a]=='"')&&data[b-1]==data[a]){++a;--b;}if(!truncate&&b-a>=capacity)return -1;size_t copied=b-a<capacity-1?b-a:capacity-1;memcpy(value,data+a,copied);*length=copied;return 1;}
   }}
  }start=end+(end<size);
 }return 0;
}
/* Existing integer readers retain their bounded parse profile. */
static inline int se_ini_lookup_ascii(const uint8_t*data,size_t size,const char*section,const char*key,uint8_t value[4096],size_t*length){
 return se_ini_lookup_ascii_n64(data,size,section,key,value,4096,0,length);
}
static inline int se_ini_read_ascii_value_n64(SeCpu*c,const SeFolders64*folders,uint64_t section_guest,uint64_t key_guest,uint64_t filename,uint8_t*text,size_t capacity,int truncate,size_t*length,int*found,int*file_present){
 if(!folders||!filename)return c->error=SE_TARGET;char section[256],key[256];if(se_ini_name(c,section_guest,section)||se_ini_name(c,key_guest,key))return c->error;
 if(se_prefs_override64_match(c,filename)){*length=0;*file_present=1;*found=se_ini_lookup_ascii_n64(se_prefs_override64_state.data,se_prefs_override64_state.size,section,key,text,capacity,truncate,length);if(*found<0)return c->error=SE_TARGET;return 0;}if(c->error)return c->error;
 {int cm=se_custom_override64_match(c,filename);if(c->error)return c->error;
  if(cm==2){*length=0;*file_present=1;*found=se_ini_lookup_ascii_n64(se_custom_override64_state.data,se_custom_override64_state.size,section,key,text,capacity,truncate,length);if(*found<0)return c->error=SE_TARGET;return 0;}
  if(cm==1){size_t clen=0;int cf=se_ini_lookup_ascii_n64(se_custom_override64_state.data,se_custom_override64_state.size,section,key,text,capacity,truncate,&clen);if(cf<0)return c->error=SE_TARGET;if(cf>0){*length=clen;*found=1;*file_present=1;return 0;}}}
 SeFolders64 mapping=*folders;mapping.flags|=SE_FOLDER_ASCII_CASEFOLD;char leaf[260];uint32_t error;int parent=se_folder_parent(c,&mapping,filename,leaf,&error),fd=-1;
 if(c->error)return c->error;if(parent<0){if(error!=2&&error!=3)return c->error=SE_TARGET;}else{fd=openat(parent,leaf,O_RDONLY|O_NOFOLLOW|O_CLOEXEC);int failure=errno;close(parent);if(fd<0&&failure!=ENOENT)return c->error=SE_TARGET;}
 *length=0;*found=0;*file_present=fd>=0;
 if(fd>=0){
  struct stat st;if(fstat(fd,&st)||!S_ISREG(st.st_mode)||st.st_size<0||st.st_size>1048576){close(fd);return c->error=SE_TARGET;}size_t size=(size_t)st.st_size;uint8_t*data=malloc(size?size:1);if(!data){close(fd);return c->error=SE_MEMORY;}size_t offset=0;
  while(offset<size){ssize_t count=read(fd,data+offset,size-offset);if(count<0&&errno==EINTR)continue;if(count<=0){free(data);close(fd);return c->error=SE_TARGET;}offset+=(size_t)count;}
  uint8_t extra;ssize_t tail=read(fd,&extra,1);int closed=close(fd);if(tail!=0||closed){free(data);return c->error=SE_TARGET;}*found=se_ini_lookup_ascii_n64(data,size,section,key,text,capacity,truncate,length);free(data);if(*found<0)return c->error=SE_TARGET;
 }
 return 0;
}
static inline int se_ini_read_ascii_value(SeCpu*c,const SeFolders64*folders,uint64_t section,uint64_t key,uint64_t filename,uint8_t text[4096],size_t*length,int*found,int*present){
 return se_ini_read_ascii_value_n64(c,folders,section,key,filename,text,4096,0,length,found,present);
}
static inline int se_ini_string_a_import(SeCpu*c,const SeFolders64*folders){
 uint64_t section_guest=se_winarg(c,0),key_guest=se_winarg(c,1),fallback=se_winarg(c,2),buffer=se_winarg(c,3);uint32_t capacity=(uint32_t)se_winarg(c,4);uint64_t filename=se_winarg(c,5);if(c->error)return c->error;
 if(!buffer||!capacity)return c->error=SE_TARGET;uint8_t*out=se_ptr(c,buffer,capacity,1);if(!out)return c->error;
 /* The native INI file profile is <=1MiB, so larger destinations need no
  * larger file scratch. Fallbacks are independently scanned without this bound. */
 size_t scratch=capacity<1048577?capacity:1048577;uint8_t*text=malloc(scratch);
 if(!text)return c->error=SE_MEMORY;
 size_t length;int found,present;int rc=se_ini_read_ascii_value_n64(c,folders,section_guest,key_guest,filename,text,scratch,1,&length,&found,&present);
 if(rc){free(text);return rc;}
 if(!present){se_win_error(c,2);if(c->error){free(text);return c->error;}}
 if(!found){free(text);return se_ini_default_string64(c,fallback,out,capacity);}
 if(length)memcpy(out,text,length);free(text);out[length]=0;return se_crt_return(c,(uint32_t)length);
}
#endif
