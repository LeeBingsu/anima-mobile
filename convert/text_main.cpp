// PC용: 엔진과 같은 코드(runner/text.h)로 프롬프트를 조건으로 바꾼다. text <모델 폴더> <글 파일> <부정 글 파일 또는 -> <나올 파일>
// 결과 = ctx(512×1024 f32) + ctx_v(같은 크기)
#ifdef __x86_64__
#define __fp16 _Float16
#include <malloc.h>
#ifndef M_PURGE
#define M_PURGE 0
#endif
#endif
#include "../runner/core.h"
int main(int, char** a) {
  auto slurp = [](S p) { std::ifstream f(p, std::ios::binary); return S(std::istreambuf_iterator<char>(f), {}); };
  V c(512 * 1024), v(512 * 1024); S neg = a[3]; auto i = encodeText(S(a[1]) + "/t/", slurp(a[2]), c.data(), 4, true, v.data(), neg == "-" ? S() : slurp(neg), 1);
  FILE* f = fopen(a[4], "wb"); fwrite(c.data(), 4, c.size(), f); fwrite(v.data(), 4, v.size(), f); fclose(f); printf("%s: qwen %zu t5 %zu neg %zu\n", a[2], i.q, i.t, i.neg);
}
