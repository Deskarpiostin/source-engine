// DXT converter to etc2. Saves alot of RAM compared to RGBA8888, but makes texture have less quality
#include "dxt2etc.h"
#include <string.h>

namespace
{
struct Pixel { int r, g, b, a; };

const int s_ETCTable[8][2] =
{
	{ 2, 8 }, { 5, 17 }, { 9, 29 }, { 13, 42 }, { 18, 60 }, { 24, 80 }, { 33, 106 }, { 47, 183 }
};

const int s_EACTable[16][8] =
{
	{ -3, -6,  -9, -15, 2, 5, 8, 14 }, { -3, -7, -10, -13, 2, 6, 9, 12 },
	{ -2, -5,  -8, -13, 1, 4, 7, 12 }, { -2, -4,  -6, -13, 1, 3, 5, 12 },
	{ -3, -6,  -8, -12, 2, 5, 7, 11 }, { -3, -7,  -9, -11, 2, 6, 8, 10 },
	{ -4, -7,  -8, -11, 3, 6, 7, 10 }, { -3, -5,  -8, -11, 2, 4, 7, 10 },
	{ -2, -6,  -8, -10, 1, 5, 7,  9 }, { -2, -5,  -8, -10, 1, 4, 7,  9 },
	{ -2, -4,  -8, -10, 1, 3, 7,  9 }, { -2, -5,  -7, -10, 1, 4, 6,  9 },
	{ -3, -4,  -7, -10, 2, 3, 6,  9 }, { -1, -2,  -3, -10, 0, 1, 2,  9 },
	{ -4, -6,  -8,  -9, 3, 5, 7,  8 }, { -3, -5,  -7,  -9, 2, 4, 6,  8 }
};

inline int Clamp( int v, int lo, int hi ) { return v < lo ? lo : ( v > hi ? hi : v ); }

void DecodeColor( const uint8_t *block, Pixel px[16], bool isDXT1 )
{
	const int c0 = block[0] | ( block[1] << 8 );
	const int c1 = block[2] | ( block[3] << 8 );

	Pixel pal[4];
	for ( int i = 0; i < 2; ++i )
	{
		const int c = i ? c1 : c0;
		const int r = c >> 11, g = ( c >> 5 ) & 63, b = c & 31;
		pal[i].r = ( r << 3 ) | ( r >> 2 );
		pal[i].g = ( g << 2 ) | ( g >> 4 );
		pal[i].b = ( b << 3 ) | ( b >> 2 );
	}

	if ( !isDXT1 || c0 > c1 )
	{
		pal[2].r = ( 2 * pal[0].r + pal[1].r ) / 3;
		pal[2].g = ( 2 * pal[0].g + pal[1].g ) / 3;
		pal[2].b = ( 2 * pal[0].b + pal[1].b ) / 3;
		pal[3].r = ( pal[0].r + 2 * pal[1].r ) / 3;
		pal[3].g = ( pal[0].g + 2 * pal[1].g ) / 3;
		pal[3].b = ( pal[0].b + 2 * pal[1].b ) / 3;
	}
	else
	{
		pal[2].r = ( pal[0].r + pal[1].r ) / 2;
		pal[2].g = ( pal[0].g + pal[1].g ) / 2;
		pal[2].b = ( pal[0].b + pal[1].b ) / 2;
		pal[3].r = pal[3].g = pal[3].b = 0;
	}

	const uint32_t bits = block[4] | ( block[5] << 8 ) | ( block[6] << 16 ) | ( (uint32_t)block[7] << 24 );
	for ( int i = 0; i < 16; ++i )
	{
		const Pixel &p = pal[( bits >> ( 2 * i ) ) & 3];
		px[i].r = p.r;
		px[i].g = p.g;
		px[i].b = p.b;
	}
}

void DecodeAlphaDXT3( const uint8_t *block, Pixel px[16] )
{
	for ( int i = 0; i < 16; ++i )
		px[i].a = ( ( block[i / 2] >> ( ( i & 1 ) * 4 ) ) & 15 ) * 17;
}

void DecodeAlphaDXT5( const uint8_t *block, Pixel px[16] )
{
	int pal[8];
	pal[0] = block[0];
	pal[1] = block[1];
	if ( pal[0] > pal[1] )
	{
		for ( int i = 1; i < 7; ++i )
			pal[i + 1] = ( ( 7 - i ) * pal[0] + i * pal[1] ) / 7;
	}
	else
	{
		for ( int i = 1; i < 5; ++i )
			pal[i + 1] = ( ( 5 - i ) * pal[0] + i * pal[1] ) / 5;
		pal[6] = 0;
		pal[7] = 255;
	}

	uint64_t bits = 0;
	for ( int i = 0; i < 6; ++i )
		bits |= (uint64_t)block[2 + i] << ( 8 * i );
	for ( int i = 0; i < 16; ++i )
		px[i].a = pal[( bits >> ( 3 * i ) ) & 7];
}

struct HalfResult
{
	int error;
	int table;
	uint8_t index[8];
};

void EncodeHalf( const Pixel *const half[8], const int base[3], HalfResult &best )
{
	int sum[8], sq[8];
	for ( int i = 0; i < 8; ++i )
	{
		const int dr = half[i]->r - base[0], dg = half[i]->g - base[1], db = half[i]->b - base[2];
		sum[i] = dr + dg + db;
		sq[i] = dr * dr + dg * dg + db * db;
	}

	best.error = 0x7fffffff;
	for ( int t = 0; t < 8; ++t )
	{
		const int small = s_ETCTable[t][0], large = s_ETCTable[t][1];
		const int mid = 3 * ( small + large ) / 2;
		int error = 0;
		uint8_t index[8];
		for ( int i = 0; i < 8; ++i )
		{
			const int mag = sum[i] < 0 ? -sum[i] : sum[i];
			const int isLarge = mag > mid;
			const int m = isLarge ? large : small;
			error += sq[i] - 2 * m * mag + 3 * m * m;
			index[i] = (uint8_t)( ( sum[i] < 0 ? 2 : 0 ) | isLarge );
		}
		if ( error < best.error )
		{
			best.error = error;
			best.table = t;
			memcpy( best.index, index, sizeof( index ) );
		}
	}
}

void EncodeColor( const Pixel px[16], uint8_t *out )
{
	int bestError = 0x7fffffff;

	for ( int flip = 0; flip < 2; ++flip )
	{
		const Pixel *half[2][8];
		int pos[2][8];
		int count[2] = { 0, 0 };
		for ( int y = 0; y < 4; ++y )
		{
			for ( int x = 0; x < 4; ++x )
			{
				const int h = ( flip ? y : x ) >> 1;
				half[h][count[h]] = &px[y * 4 + x];
				pos[h][count[h]] = x * 4 + y;
				++count[h];
			}
		}

		int avg[2][3];
		for ( int h = 0; h < 2; ++h )
		{
			int r = 0, g = 0, b = 0;
			for ( int i = 0; i < 8; ++i )
			{
				r += half[h][i]->r;
				g += half[h][i]->g;
				b += half[h][i]->b;
			}
			avg[h][0] = ( r + 4 ) / 8;
			avg[h][1] = ( g + 4 ) / 8;
			avg[h][2] = ( b + 4 ) / 8;
		}

		int q[2][3], base[2][3];
		bool diff = true;
		for ( int c = 0; c < 3; ++c )
		{
			q[0][c] = ( avg[0][c] * 31 + 127 ) / 255;
			q[1][c] = ( avg[1][c] * 31 + 127 ) / 255;
			const int d = q[1][c] - q[0][c];
			if ( d < -4 || d > 3 )
				diff = false;
		}
		for ( int h = 0; h < 2; ++h )
		{
			for ( int c = 0; c < 3; ++c )
			{
				if ( diff )
				{
					base[h][c] = ( q[h][c] << 3 ) | ( q[h][c] >> 2 );
				}
				else
				{
					q[h][c] = ( avg[h][c] * 15 + 127 ) / 255;
					base[h][c] = q[h][c] * 17;
				}
			}
		}

		HalfResult result[2];
		EncodeHalf( half[0], base[0], result[0] );
		EncodeHalf( half[1], base[1], result[1] );

		const int error = result[0].error + result[1].error;
		if ( error >= bestError )
			continue;
		bestError = error;

		for ( int c = 0; c < 3; ++c )
			out[c] = diff ? (uint8_t)( ( q[0][c] << 3 ) | ( ( q[1][c] - q[0][c] ) & 7 ) )
						  : (uint8_t)( ( q[0][c] << 4 ) | q[1][c] );
		out[3] = (uint8_t)( ( result[0].table << 5 ) | ( result[1].table << 2 ) | ( diff ? 2 : 0 ) | flip );

		uint32_t msb = 0, lsb = 0;
		for ( int h = 0; h < 2; ++h )
		{
			for ( int i = 0; i < 8; ++i )
			{
				msb |= (uint32_t)( result[h].index[i] >> 1 ) << pos[h][i];
				lsb |= (uint32_t)( result[h].index[i] & 1 ) << pos[h][i];
			}
		}
		out[4] = (uint8_t)( msb >> 8 );
		out[5] = (uint8_t)msb;
		out[6] = (uint8_t)( lsb >> 8 );
		out[7] = (uint8_t)lsb;
	}
}

void EncodeAlpha( const Pixel px[16], uint8_t *out )
{
	int lo = 255, hi = 0;
	for ( int i = 0; i < 16; ++i )
	{
		if ( px[i].a < lo ) lo = px[i].a;
		if ( px[i].a > hi ) hi = px[i].a;
	}

	int bestBase = lo, bestMult = 1, bestTable = 13;
	uint64_t bestBits = 0;

	if ( lo == hi )
	{
		// table 13, index 4 is a modifier of zero
		for ( int i = 0; i < 16; ++i )
			bestBits |= (uint64_t)4 << ( 45 - 3 * i );
	}
	else
	{
		int bestError = 0x7fffffff;
		for ( int t = 0; t < 16; ++t )
		{
			const int tmin = s_EACTable[t][3], tmax = s_EACTable[t][7];
			const int mult = Clamp( ( hi - lo + ( tmax - tmin ) / 2 ) / ( tmax - tmin ), 1, 15 );
			const int base = Clamp( ( lo + hi - ( tmin + tmax ) * mult + 1 ) / 2, 0, 255 );

			int value[8];
			for ( int j = 0; j < 8; ++j )
				value[j] = Clamp( base + s_EACTable[t][j] * mult, 0, 255 );

			int error = 0;
			uint64_t bits = 0;
			for ( int i = 0; i < 16 && error < bestError; ++i )
			{
				const int a = px[( i & 3 ) * 4 + ( i >> 2 )].a;		// column major
				int bestJ = 0, bestD = 0x7fffffff;
				for ( int j = 0; j < 8; ++j )
				{
					const int d = ( value[j] - a ) * ( value[j] - a );
					if ( d < bestD )
					{
						bestD = d;
						bestJ = j;
					}
				}
				error += bestD;
				bits |= (uint64_t)bestJ << ( 45 - 3 * i );
			}

			if ( error < bestError )
			{
				bestError = error;
				bestBase = base;
				bestMult = mult;
				bestTable = t;
				bestBits = bits;
			}
		}
	}

	out[0] = (uint8_t)bestBase;
	out[1] = (uint8_t)( ( bestMult << 4 ) | bestTable );
	for ( int i = 0; i < 6; ++i )
		out[2 + i] = (uint8_t)( bestBits >> ( 40 - 8 * i ) );
}
} // namespace

size_t DXT2ETC_Size( int width, int height, bool hasAlpha )
{
	return (size_t)( ( width + 3 ) / 4 ) * ( ( height + 3 ) / 4 ) * ( hasAlpha ? 16 : 8 );
}

void DXT2ETC_Convert( const void *src, void *dst, int width, int height, int dxtVersion )
{
	const uint8_t *in = (const uint8_t *)src;
	uint8_t *out = (uint8_t *)dst;
	const int blocks = ( ( width + 3 ) / 4 ) * ( ( height + 3 ) / 4 );

	for ( int i = 0; i < blocks; ++i )
	{
		Pixel px[16];
		if ( dxtVersion == 1 )
		{
			DecodeColor( in, px, true );
			in += 8;
		}
		else
		{
			if ( dxtVersion == 3 )
				DecodeAlphaDXT3( in, px );
			else
				DecodeAlphaDXT5( in, px );
			DecodeColor( in + 8, px, false );
			in += 16;

			EncodeAlpha( px, out );
			out += 8;
		}
		EncodeColor( px, out );
		out += 8;
	}
}
