/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
#pragma once

#include "whale_ort_api.hpp"

extern "C" const whale_ort::Base* OrtGetApiBase();

/** 假 ORT 手里还有多少东西没放掉。 */
long mockAlive();
/** 从上次 [mockFailAt] 起一共调了多少次。 */
long mockCalls();
/** 从现在起数，第 [call] 次调用报错；0 = 都不报。 */
void mockFailAt(long call);
