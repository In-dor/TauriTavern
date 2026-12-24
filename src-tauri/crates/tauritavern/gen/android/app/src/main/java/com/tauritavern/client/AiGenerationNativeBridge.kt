package com.tauritavern.client

object AiGenerationNativeBridge {
  @JvmStatic
  external fun cancelTask(taskId: String): Boolean
}
