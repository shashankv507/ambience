package dev.ambience.acoustics.math

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Bounded nonlinear least squares: Levenberg–Marquardt with Marquardt (Jacobian
 * column) scaling and projection onto the box. Stands in for scipy's
 * `least_squares(method="trf", x_scale="jac")`; the iterates differ, so ports
 * are checked on fit *outcomes* (error, limits), not on exact parameters.
 * As in scipy, [maxEvaluations] counts residual evaluations made for steps,
 * not those used for the finite-difference Jacobian.
 */
class LeastSquares(
    private val maxEvaluations: Int = 2000,
    private val ftol: Double = 1e-8,
    private val xtol: Double = 1e-8,
    private val gtol: Double = 1e-8,
) {
    data class Result(val x: DoubleArray, val cost: Double, val evaluations: Int)

    fun solve(residuals: (DoubleArray) -> DoubleArray, x0: DoubleArray, lb: DoubleArray, ub: DoubleArray): Result {
        val n = x0.size
        var x = DoubleArray(n) { x0[it].coerceIn(lb[it], ub[it]) }
        var r = residuals(x)
        var cost = 0.5 * r.sumOf { it * it }
        var evals = 1
        var lambda = 1e-3
        while (evals < maxEvaluations) {
            val jac = jacobian(residuals, x, r, lb, ub)
            val m = r.size
            val a = Array(n) { DoubleArray(n) }
            val g = DoubleArray(n)
            for (i in 0 until n) {
                for (j in i until n) {
                    var s = 0.0
                    for (k in 0 until m) s += jac[i][k] * jac[j][k]
                    a[i][j] = s; a[j][i] = s
                }
                var s = 0.0
                for (k in 0 until m) s += jac[i][k] * r[k]
                g[i] = s
            }
            // active set: on a bound (within a relative margin) with the descent direction pointing out
            val free = (0 until n).filter { i ->
                val margin = 1e-7 * max(1.0, ub[i] - lb[i])
                !((x[i] <= lb[i] + margin && g[i] > 0) || (x[i] >= ub[i] - margin && g[i] < 0))
            }
            if (free.isEmpty() || free.maxOf { abs(g[it]) } < gtol) return Result(x, cost, evals)
            var improved = false
            while (evals < maxEvaluations) {
                val nf = free.size
                val aa = Array(nf) { i -> DoubleArray(nf) { j ->
                    a[free[i]][free[j]] + if (i == j) lambda * max(a[free[i]][free[i]], 1e-12) else 0.0 } }
                val reduced = solveSymmetric(aa, DoubleArray(nf) { -g[free[it]] }) ?: run { lambda *= 10; null } ?: continue
                val step = DoubleArray(n).also { st -> free.forEachIndexed { k, i -> st[i] = reduced[k] } }
                val xNew = DoubleArray(n) { (x[it] + step[it]).coerceIn(lb[it], ub[it]) }
                val rNew = residuals(xNew)
                evals++
                val newCost = 0.5 * rNew.sumOf { it * it }
                if (newCost < cost) {
                    val dCost = cost - newCost
                    val dx = sqrt((0 until n).sumOf { (xNew[it] - x[it]) * (xNew[it] - x[it]) })
                    val xn = sqrt(x.sumOf { it * it })
                    x = xNew; r = rNew; cost = newCost
                    lambda = max(lambda / 3, 1e-12)
                    improved = true
                    if (dCost < ftol * cost || dx < xtol * (xtol + xn)) return Result(x, cost, evals)
                    break
                }
                lambda *= 4
                if (lambda > 1e12) return Result(x, cost, evals)
            }
            if (!improved) break
        }
        return Result(x, cost, evals)
    }

    /** Forward differences, stepping inward when the forward step would leave the box. */
    private fun jacobian(f: (DoubleArray) -> DoubleArray, x: DoubleArray, r: DoubleArray, lb: DoubleArray, ub: DoubleArray): Array<DoubleArray> {
        val eps = sqrt(Math.ulp(1.0))
        return Array(x.size) { j ->
            var h = eps * max(1.0, abs(x[j]))
            if (x[j] + h > ub[j]) h = -h
            val xp = x.copyOf(); xp[j] += h
            val rp = f(xp)
            DoubleArray(r.size) { (rp[it] - r[it]) / h }
        }
    }

    /** Cholesky solve; null if not positive definite. */
    private fun solveSymmetric(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
        val n = b.size
        val l = Array(n) { DoubleArray(n) }
        for (i in 0 until n) {
            for (j in 0..i) {
                var s = a[i][j]
                for (k in 0 until j) s -= l[i][k] * l[j][k]
                if (i == j) { if (s <= 0) return null; l[i][i] = sqrt(s) } else l[i][j] = s / l[j][j]
            }
        }
        val y = DoubleArray(n)
        for (i in 0 until n) { var s = b[i]; for (k in 0 until i) s -= l[i][k] * y[k]; y[i] = s / l[i][i] }
        val x = DoubleArray(n)
        for (i in n - 1 downTo 0) { var s = y[i]; for (k in i + 1 until n) s -= l[k][i] * x[k]; x[i] = s / l[i][i] }
        return x
    }
}
