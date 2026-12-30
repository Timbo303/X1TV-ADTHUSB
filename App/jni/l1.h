// SPDX-License-Identifier: GPL-2.0-only
#ifndef X1_L1_H
#define X1_L1_H
#include <stdint.h>
// PLP ids of the first subframe (with LLS flags) and the BSID, or -1 if the
// L1-Basic registers and L1-Detail do not parse consistently.
int l1_plps(const uint8_t basic_registers[29], const uint8_t *detail, int detail_size,
            int *ids, int *lls, int max, int *bsid);
#endif
