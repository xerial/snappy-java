/*--------------------------------------------------------------------------
 *  Copyright 2026 Taro L. Saito
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *--------------------------------------------------------------------------*/
package org.xerial.snappy;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * BitShuffle interface. The implementation can be the JNI binding or the pure-java implementation. Offsets and lengths
 * are in bytes, and each method returns the number of bytes processed.
 */
interface BitShuffleApi
{
    int shuffle(Object input, int inputOffset, int typeSize, int byteLength, Object output, int outputOffset)
            throws IOException;

    int shuffleDirectBuffer(ByteBuffer input, int inputOffset, int typeSize, int byteLength, ByteBuffer output, int outputOffset)
            throws IOException;

    int unshuffle(Object input, int inputOffset, int typeSize, int byteLength, Object output, int outputOffset)
            throws IOException;

    int unshuffleDirectBuffer(ByteBuffer input, int inputOffset, int typeSize, int byteLength, ByteBuffer output, int outputOffset)
            throws IOException;
}
