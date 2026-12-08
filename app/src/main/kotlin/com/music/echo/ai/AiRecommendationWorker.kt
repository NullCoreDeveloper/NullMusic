package echo.music.iad1tya.ai

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

class AiRecommendationWorker(appContext: Context, workerParams: WorkerParameters) :
  CoroutineWorker(appContext, workerParams) {

  override suspend fun doWork(): Result {
    return try {
      val genResult = AiRecommendationHelper.generateRecommendations(applicationContext)
      if (genResult.isSuccess) Result.success() else Result.retry()
    } catch (e: Exception) {
      e.printStackTrace()
      Result.retry()
    }
  }
}
