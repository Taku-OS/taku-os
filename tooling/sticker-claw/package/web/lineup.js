export function arrangement(n, order, preferred){
 const fallback = '12345678'.slice(0,n)
 return typeof order === 'string' && [...order].sort().join('')===fallback ? order : preferred || fallback
}

// Center the front row independently. Keep the original 3x2 positions for six toys.
export function layout(n){
 if(n===7||n===8){
  // Three ledges let every toy keep a distinct target in both the scene and touch plane.
  const rows = [[-1.55,0,1.55], n===7 ? [-.83,.83] : [-1.67,-.17,1.37], [-.89,.86]]
  const slots = rows.flatMap((row,r)=>row.map(x=>({
   x, z:[-1.12,-.01,1.08][r], height:[3.64,3.04,2.44][r], columns:row.length, rear:r===0
  })))
  return {slots,home:n-2}
 }
 const rearCount = n<4 ? 0 : Math.floor(n/2)
 const slots = Array.from({length:n}, (_,i)=>{
  const rear = i<rearCount
  const columns = rear ? rearCount : n-rearCount
  const column = rear ? i : i-rearCount
  return {rear, x:(column-(columns-1)/2)*(columns===2?2.03:1.53), z:rear?-.82:n<4?.09:.77, columns}
 })
 return {slots, home:rearCount+Math.floor((n-rearCount-1)/2)}
}
