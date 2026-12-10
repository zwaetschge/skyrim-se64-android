/* Typed Win64 UCRT ctype classification and tolower in the unchanged "C"
 * locale. Classification returns table&mask using the classic MSVC _ctype
 * C-locale masks (_UPPER1 _LOWER2 _DIGIT4 _SPACE8 _HEX0x80 _ALPHA0x100);
 * only zero/nonzero is the documented contract. Bytes 0x80..0xff classify
 * as nothing in the C locale. Arguments outside EOF..255 are undefined in C
 * and stop. tolower maps only 'A'..'Z' (UCRT __ascii_tolower). */
#ifndef SE64_CTYPE64_H
#define SE64_CTYPE64_H
#include "runtime.h"
enum{SE_CTYPE_SPACE,SE_CTYPE_DIGIT,SE_CTYPE_ALPHA,SE_CTYPE_ALNUM,SE_CTYPE_UPPER,SE_CTYPE_XDIGIT,SE_CTYPE_TOLOWER};
static inline uint32_t se_ctype_c_table64(int32_t v){
 if(v<0||v>127)return 0;
 if(v>='0'&&v<='9')return 0x84;
 if(v>='A'&&v<='Z')return v<='F'?0x181:0x101;
 if(v>='a'&&v<='z')return v<='f'?0x182:0x102;
 if((v>=9&&v<=13))return 0x28;
 if(v==' ')return 0x48;
 if(v<32||v==127)return 0x20;
 return 0x10;
}
static inline int se_ctype_import64(SeCpu*c,unsigned kind){
 if(c->error)return c->error;
 int32_t v=(int32_t)(uint32_t)c->r[1];
 if(kind>SE_CTYPE_TOLOWER)return c->error=SE_TARGET;
 /* Windows UCRT release _pctype has a 128-entry negative prefix for sign-extended
  * `char` bytes (-128..-1, e.g. UTF-8/non-ASCII form names via `movsx ecx, byte ptr`),
  * all classifying as 0 in the "C" locale. */
 if(kind!=SE_CTYPE_TOLOWER&&(v<-128||v>255))return c->error=SE_TARGET;
 static const uint32_t masks[]={0x8,0x4,0x103,0x107,0x1,0x80};
 uint64_t ret=se_load(c,c->r[4],8);if(c->error)return c->error;
 uint32_t result=kind==SE_CTYPE_TOLOWER?(uint32_t)(v>='A'&&v<='Z'?v+('a'-'A'):v):se_ctype_c_table64(v)&masks[kind];
 c->r[0]=result;c->rip=ret;c->r[4]+=8;return SE_OK;
}
#endif
