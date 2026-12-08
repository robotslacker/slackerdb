# Split each "is primary for term" attach into stages from one node log.
function ms(ts,  a,b){ split(ts,a,":"); return (a[1]*3600+a[2]*60+a[3])*1000 }
{ t=ms($2) }
/Standby listener closed/          { c=t; s=m=y=0 }
/Instance started successful/      { s=t }
/Instance mounted at DuckLake/     { m=t }
/System database mounted/          { y=t }
/is primary for term/ && c && s && m {
  match($0,/term [0-9]+/); term=substr($0,RSTART+5,RLENGTH-5)
  match($0,/attach [0-9]+ ms/); total=substr($0,RSTART+7,RLENGTH-10)
  printf "%s,%s,%s,%d,%d,%d,%d\n", FILENAME, term, total, s-c, m-s, (y?y-m:0), t-(y?y:m)
  c=0 }
