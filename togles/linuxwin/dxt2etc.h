// DXT to etc2 converter header
#ifndef DXT2ETC_H
#define DXT2ETC_H

#include <stddef.h>
#include <stdint.h>

size_t DXT2ETC_Size( int width, int height, bool hasAlpha );

void DXT2ETC_Convert( const void *src, void *dst, int width, int height, int dxtVersion );

#endif // DXT2ETC_H
