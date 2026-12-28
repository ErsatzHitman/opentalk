/* A low-level keyboard hook gets no user pointer and Blood has no mutable globals: this one word
   holds the handle of the state box. Written and read on the hook thread only. */
static unsigned long long cell;
void otk_cell_set(unsigned long long v) { cell = v; }
unsigned long long otk_cell_get(void) { return cell; }
