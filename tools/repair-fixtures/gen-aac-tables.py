#!/usr/bin/env python3
"""Prints the table body of AacTables.kt (G02-E) from a copy of FFmpeg's libavcodec/aactab.c given as argv[1].

The tables are the ISO/IEC 14496-3 AAC-LC Huffman codebooks and scalefactor-band offsets; aactab.c is only the copy read.
"""
import re, sys
s = open(sys.argv[1]).read()
def arr(name):
    m = re.search(r'(?:static\s+)?const\s+\w+\s+' + re.escape(name) + r'\s*\[[^\]]*\]\s*=\s*\{(.*?)\};', s, re.S)
    body = re.sub(r'/\*.*?\*/', '', m.group(1), flags=re.S)
    return [int(x, 0) for x in re.findall(r'0x[0-9a-fA-F]+|\d+', body)]
def emit(k, vals):
    rows = ['        ' + ', '.join(str(v) for v in vals[i:i + 16]) + ',' for i in range(0, len(vals), 16)]
    print(f'    val {k}: IntArray = intArrayOf(\n' + '\n'.join(rows) + '\n    )\n')
emit('SF_CODES', arr('ff_aac_scalefactor_code')); emit('SF_BITS', arr('ff_aac_scalefactor_bits'))
for i in range(1, 12):
    emit(f'CODES{i}', arr(f'codes{i}')); emit(f'BITS{i}', arr(f'bits{i}'))
for r in ['48', '32', '24', '16', '8']:
    emit(f'SWB_1024_{r}', arr(f'swb_offset_1024_{r}'))
for r in ['48', '24', '16', '8']:
    emit(f'SWB_128_{r}', arr(f'swb_offset_128_{r}'))
